package com.noop.biohack

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import android.database.sqlite.SQLiteOpenHelper
import android.os.Build
import com.noop.biohack.pk.DoseNoteMood
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseSessionNote
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedEffectSpec
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkPresetMode
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.PkSteadyState
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.biohack.pk.UnitFamily
import com.noop.biohack.twin.CritterSpeciesId
import com.noop.biohack.twin.GooseTwinPersistedState
import com.noop.biohack.twin.SocketSlot
import com.noop.biohack.twin.SpeciationLineage
import com.noop.biohack.twin.TwinPropId
import com.noop.biohack.twin.TwinVoiceRegister
import com.noop.stability.DbMaintenanceResult
import com.noop.stability.SqliteMaintenance
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.math.sin

data class StackCompound(
    val id: String,
    val name: String,
    val defaultDoseMg: Double,
    val halfLifeHours: Double,
    val timingLabel: String,
    val active: Boolean = true,
)

/**
 * Explicit wearer-supplied per-compound personal half-life override (`PkProvenanceTier.USER_OVERRIDE`).
 * Never fabricated from population CYP multipliers.
 */
data class PkCompoundOverride(
    val compoundId: String,
    val overrideHalfLifeHours: Double,
    val note: String = "",
    val updatedAtEpochSec: Long = 0L,
) {
    init {
        require(compoundId.isNotBlank()) { "compoundId must not be blank" }
        require(overrideHalfLifeHours.isFinite() && overrideHalfLifeHours > 0.0) {
            "overrideHalfLifeHours must be finite and > 0"
        }
    }
}

data class MetabolicDayLog(
    val date: String,
    val lastMealEpochSec: Long? = null,
    val bedtimeEpochSec: Long? = null,
    val alcoholUnits: Double = 0.0,
    val electrolytesMg: Double = 0.0,
    val rhrNadirOffsetHours: Double? = null,
    val confounders: Set<ConfounderType> = emptySet(),
    val notes: String = "",
)

data class StoredSailingSession(
    val report: SailingSessionReport,
    val hrProfilePreviewBpm: List<Double> = emptyList(),
)

data class PkFoodSuppression(
    val externalRefId: String,
    val reason: String,
    val suppressedAtEpochSec: Long,
) {
    init {
        require(externalRefId.isNotBlank()) { "externalRefId must not be blank" }
        require(reason.isNotBlank()) { "reason must not be blank" }
    }
}

enum class FoodDoseUpsertStatus {
    INSERTED,
    UPDATED,
    SKIPPED_SUPPRESSED,
    SKIPPED_USER_MODIFIED,
}

data class ScheduledDoseConfirmation(
    val scheduleId: String,
    val slotKey: String,
    val doseEvent: DoseEvent,
) {
    init {
        require(scheduleId.isNotBlank()) { "scheduleId must not be blank" }
        require(slotKey.isNotBlank()) { "slotKey must not be blank" }
    }
}

/**
 * Reusable reconstitution / capsule / click-pen preset stored in `pk_presets` (schema v4).
 * Strictly arithmetic conversion metadata — zero medical or dosing advice.
 */
data class PkPreset(
    val id: String,
    val compoundId: String,
    val label: String,
    val mode: PkPresetMode,
    val unitStrengthMg: Double? = null,
    val vialMg: Double? = null,
    val diluentMl: Double? = null,
    val defaultCountOrDose: Double,
    val unit: DoseUnit = DoseUnit.MG,
    val createdAtEpochSec: Long = 0L,
) {
    init {
        require(id.isNotBlank()) { "preset id must not be blank" }
        require(compoundId.isNotBlank()) { "preset compoundId must not be blank" }
        require(label.isNotBlank()) { "preset label must not be blank" }
        require(defaultCountOrDose.isFinite() && defaultCountOrDose > 0.0) {
            "defaultCountOrDose must be finite and > 0"
        }
        if (unitStrengthMg != null) {
            require(unitStrengthMg.isFinite() && unitStrengthMg > 0.0) {
                "unitStrengthMg must be finite and > 0"
            }
        }
        if (vialMg != null) {
            require(vialMg.isFinite() && vialMg > 0.0) { "vialMg must be finite and > 0" }
        }
        if (diluentMl != null) {
            require(diluentMl.isFinite() && diluentMl > 0.0) { "diluentMl must be finite and > 0" }
        }
    }
}

/**
 * Remaining supply counter per compound stored in `pk_inventory` (schema v4).
 * Auto-decrements (clamped `>= 0`) when confirmed doses are inserted for [compoundId].
 */
data class PkInventoryItem(
    val compoundId: String,
    val unitLabel: String,
    val remainingAmount: Double,
    val lowThreshold: Double = 0.0,
    val updatedAtEpochSec: Long = 0L,
) {
    init {
        require(compoundId.isNotBlank()) { "inventory compoundId must not be blank" }
        require(unitLabel.isNotBlank()) { "inventory unitLabel must not be blank" }
        require(remainingAmount.isFinite() && remainingAmount >= 0.0) {
            "remainingAmount must be finite and >= 0"
        }
        require(lowThreshold.isFinite() && lowThreshold >= 0.0) {
            "lowThreshold must be finite and >= 0"
        }
    }

    val isLowSupply: Boolean get() = lowThreshold > 0.0 && remainingAmount <= lowThreshold
}

internal val DoseSourceKind.isFoodDerived: Boolean
    get() = this == DoseSourceKind.FOOD_LOG_MEASURED || this == DoseSourceKind.FOOD_LOG_ESTIMATED

data class BiohackRestoreSummary(
    val schemaVersion: Int,
    val exportedAtMs: Long,
    val stackCount: Int,
    val doseCount: Int,
    val protocolCount: Int,
    val observationCount: Int,
    val evidenceCount: Int,
    val metabolicCount: Int,
    val sailingCount: Int,
    val biomarkerPanelCount: Int,
    val scheduleCount: Int = 0,
    val customCompoundCount: Int = 0,
    val compoundOverrideCount: Int = 0,
    val doseNoteCount: Int = 0,
    val foodSuppressionCount: Int = 0,
    val presetCount: Int = 0,
    val inventoryCount: Int = 0,
) {
    val totalRecords: Int
        get() = stackCount + doseCount + protocolCount + evidenceCount +
            metabolicCount + sailingCount + biomarkerPanelCount +
            scheduleCount + customCompoundCount + compoundOverrideCount +
            doseNoteCount + foodSuppressionCount + presetCount + inventoryCount
}

class BiohackBackupException(message: String, cause: Throwable? = null) :
    IllegalArgumentException(message, cause)

internal fun foodSourceId(ref: String?): String? =
    ref?.takeIf { it.startsWith("food:") }?.removePrefix("food:")?.substringBeforeLast(':')

/**
 * 100% local, zero-network persistence contract for Goose Biohack Lab:
 * stacks, dose logs, timestamped session notes, food-sync suppressions, recurring PK schedules,
 * custom compounds, personal half-life overrides, N-of-1 protocols, preserved Evidence Ledger,
 * metabolic timestamps, sailing telemetry sessions, and bloodwork biomarker panels.
 */
interface BiohackStore {
    fun listStack(): List<StackCompound>
    fun upsertStackCompound(item: StackCompound)
    fun logDose(event: DoseEvent)
    fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>): Boolean
    fun originalDose(id: String): DoseEvent?
    fun updateDose(event: DoseEvent)
    fun deleteDose(id: String): Boolean
    fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean = false): Boolean
    fun restoreDeletedDose(id: String, operationId: String): Boolean
    fun doseRetired(id: String): Boolean
    fun capturedStock(id: String): Pair<PkInventoryItem, Double>?
    fun saveRecovery(id: String, payload: String)
    fun deleteRecovery(id: String)
    fun recoveries(): Map<String, String>
    fun getDoseById(id: String): DoseEvent?
    fun findDoseByExternalRef(externalRefId: String): DoseEvent?
    fun upsertFoodDerivedDose(event: DoseEvent): FoodDoseUpsertStatus
    fun suppressExternalRef(
        externalRefId: String,
        reason: String = SUPPRESSION_REASON_USER_DELETED,
        suppressedAtEpochSec: Long = System.currentTimeMillis() / 1_000L,
    )
    fun isExternalRefSuppressed(externalRefId: String): Boolean
    fun listFoodSuppressions(): List<PkFoodSuppression>
    fun deleteOrphanFoodDoses(
        dayStartEpochSec: Long,
        dayEndEpochSec: Long,
        activeExternalRefs: Set<String>,
        removedFoodIds: Set<String>? = null,
    ): Int
    fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean
    fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int
    fun insertDoseNote(note: DoseSessionNote)
    fun getDoseNotes(doseId: String): List<DoseSessionNote>
    fun listAllDoseNotes(): List<DoseSessionNote>
    fun deleteDoseNote(noteId: String): Boolean
    fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent>
    /**
     * Queries doses over `[startEpochSec - recommendedLookbackSec(maxHalfLifeHours), endEpochSec]`
     * so long-acting depots (e.g., weekly GLP-1s) never start artificially zeroed at the left edge.
     */
    fun dosesForWindowWithLookback(
        startEpochSec: Long,
        endEpochSec: Long,
        maxHalfLifeHours: Double,
    ): List<DoseEvent> {
        val lookbackSec = PkSteadyState.recommendedLookbackSec(maxHalfLifeHours)
        val queryStart = if (startEpochSec < Long.MIN_VALUE + lookbackSec) {
            Long.MIN_VALUE
        } else {
            startEpochSec - lookbackSec
        }
        return dosesForWindow(queryStart, endEpochSec)
    }
    fun listAllDoses(): List<DoseEvent>
    /** F2: live doses whose external ref starts with [prefix], in (takenAt, id) order; an index range on SQLite. */
    fun dosesWithExternalRefPrefix(prefix: String): List<DoseEvent> =
        listAllDoses().filter { it.externalRefId?.startsWith(prefix) == true }
    /** Live rows in (takenAt, id) order, preserving literal units and absent historical fields. */
    fun doseExportPayloads(): List<String>
    /**
     * Returns up to [limit] most recent doses ordered newest-first (`takenAt DESC, id DESC`),
     * backed by `idx_doses_takenAt` on SQLite so callers never scan a full lifetime table.
     */
    fun recentDoses(limit: Int): List<DoseEvent> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return emptyList()
        return listAllDoses().asReversed().take(safeLimit)
    }
    fun listSchedules(): List<DoseSchedule>
    fun activeSchedules(): List<DoseSchedule> = listSchedules().filter { it.active }
    fun upsertSchedule(schedule: DoseSchedule)
    fun deleteSchedule(id: String): Boolean
    fun listCustomCompounds(): List<PkCompoundSpec>
    fun upsertCustomCompound(spec: PkCompoundSpec)
    fun deleteCustomCompound(id: String): Boolean
    fun listCompoundOverrides(): List<PkCompoundOverride>
    fun getCompoundOverride(compoundId: String): PkCompoundOverride?
    fun upsertCompoundOverride(override: PkCompoundOverride)
    fun deleteCompoundOverride(compoundId: String): Boolean
    fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?)
    fun listPresets(compoundId: String? = null): List<PkPreset>
    fun upsertPreset(preset: PkPreset)
    fun deletePreset(id: String): Boolean
    fun listInventory(): List<PkInventoryItem>
    fun getInventory(compoundId: String): PkInventoryItem?
    fun upsertInventory(item: PkInventoryItem)
    fun deleteInventory(compoundId: String): Boolean
    fun listTrials(): List<TrialRecord>
    fun activeTrial(): TrialRecord?
    fun saveTrial(trial: TrialRecord)
    fun listEvidence(): List<EvidenceEntry>
    fun saveEvidence(entry: EvidenceEntry)
    fun metabolicLog(date: String): MetabolicDayLog?
    fun listMetabolicLogs(): List<MetabolicDayLog>
    fun saveMetabolicLog(log: MetabolicDayLog)
    fun listSailingSessions(): List<StoredSailingSession>
    fun saveSailingSession(session: StoredSailingSession)
    fun listBiomarkerPanels(): List<BiomarkerPanel>
    fun saveBiomarkerPanel(panel: BiomarkerPanel)
    fun exportBackupJson(nowMs: Long = System.currentTimeMillis()): String
    fun importBackupJson(json: String): BiohackRestoreSummary
    fun runMaintenance(): DbMaintenanceResult
    /** Writes a transactionally consistent standalone SQLite snapshot to [staged] via `VACUUM INTO`. */
    fun snapshotTo(staged: File): Boolean = false
    fun readTwinStateJson(key: String = TWIN_STATE_SINGLETON_KEY): String? = null
    fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int = GooseTwinPersistedState.CURRENT_SCHEMA_VERSION,
        key: String = TWIN_STATE_SINGLETON_KEY,
    ) {}
    fun readTwinState(key: String = TWIN_STATE_SINGLETON_KEY): GooseTwinPersistedState? =
        readTwinStateJson(key)?.let(GooseTwinStateJsonCodec::decodeOrNull)
    fun writeTwinState(
        state: GooseTwinPersistedState,
        key: String = TWIN_STATE_SINGLETON_KEY,
    ) {
        writeTwinStateJson(
            payloadJson = GooseTwinStateJsonCodec.encode(state),
            updatedEpochSec = state.updatedEpochSec,
            schemaVersion = state.schemaVersion,
            key = key,
        )
    }
    fun clearAll()

    companion object {
        const val SUPPRESSION_REASON_USER_DELETED = "USER_DELETED"
        const val SUPPRESSION_REASON_MANUAL_OVERLAP = "MANUAL_OVERLAP"
        const val TWIN_STATE_SINGLETON_KEY = "twin_vault_v1"
    }
}

/** Off-Main `Dispatchers.IO` helper reading [GooseTwinPersistedState] from `goose_twin_state`. */
suspend fun BiohackStore.loadTwinState(
    key: String = BiohackStore.TWIN_STATE_SINGLETON_KEY,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
): GooseTwinPersistedState? = withContext(ioDispatcher) {
    readTwinState(key)
}

/** Off-Main `Dispatchers.IO` helper writing [GooseTwinPersistedState] to `goose_twin_state`. */
suspend fun BiohackStore.saveTwinState(
    state: GooseTwinPersistedState,
    key: String = BiohackStore.TWIN_STATE_SINGLETON_KEY,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) = withContext(ioDispatcher) {
    writeTwinState(state, key)
}

/**
 * Compact, fail-closed JSON codec for `goose_twin_state` (`~320-600 B` UTF-8, zero PII).
 * Corrupted or unknown payloads fail closed to `null` (or default state) without throwing.
 */
object GooseTwinStateJsonCodec {

    fun encode(state: GooseTwinPersistedState): String {
        val obj = JSONObject().apply {
            put("v", state.schemaVersion)
            put("seedHex", state.vaultSeedHex)
            put("genesisSec", state.genesisReplayedAtEpochSec)
            state.lastEvaluatedDayIso?.let { put("lastEvalDay", it) }
            put("xp", state.lifetimeXp)
            put("lv", state.level)
            put("lin", state.activeLineage.name)
            put("stg", state.activeStage)
            state.chimeraSecondary?.let { put("chim", it.name) }
            put("gearMaskHex", String.format(Locale.US, "%016x", state.unlockedGearMask))
            put("specMask", state.unlockedSpecimensMask)
            put("species", state.species.name)
            state.pinnedHeadOverride?.let { put("headPin", it.name) }
            state.pinnedMountOverride?.let { put("mountPin", it.name) }
            put("voice", state.voiceRegister.name)
            put("updatedSec", state.updatedEpochSec)
        }
        return obj.toString()
    }

    fun decodeOrNull(rawJson: String): GooseTwinPersistedState? {
        if (rawJson.isBlank()) return null
        return try {
            val obj = JSONObject(rawJson)
            val version = obj.optInt("v", GooseTwinPersistedState.CURRENT_SCHEMA_VERSION)
            if (version < 1) return null
            val seedHex = obj.optString("seedHex", GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX)
                .ifBlank { GooseTwinPersistedState.DEFAULT_VAULT_SEED_HEX }
            val genesisSec = obj.optLong("genesisSec", 0L).coerceAtLeast(0L)
            val lastEvalDay = if (obj.has("lastEvalDay") && !obj.isNull("lastEvalDay")) {
                obj.optString("lastEvalDay").takeIf { it.isNotBlank() }
            } else {
                null
            }
            val xp = obj.optLong("xp", 0L).coerceAtLeast(0L)
            val level = obj.optInt("lv", 1).coerceIn(1, 200)
            val lineage = parseEnumOrDefault(obj.optString("lin", ""), SpeciationLineage.ZEN_LOTUS)
            val stage = obj.optInt("stg", 1).coerceIn(1, 4)
            val chimera = if (obj.has("chim") && !obj.isNull("chim")) {
                parseEnumOrNull<SpeciationLineage>(obj.optString("chim", ""))
            } else {
                null
            }
            val maskHex = obj.optString("gearMaskHex", "")
            val gearMask = if (maskHex.isNotBlank()) {
                java.lang.Long.parseUnsignedLong(maskHex, 16)
            } else {
                TwinPropId.COACH_PEEK_BUBBLE.bitMask
            }
            val specMask = obj.optInt("specMask", 0)
            val species = parseEnumOrDefault(obj.optString("species", ""), CritterSpeciesId.STARTER_GOOSE)
            val headPin = if (obj.has("headPin") && !obj.isNull("headPin")) {
                parseEnumOrNull<TwinPropId>(obj.optString("headPin", ""))
                    ?.takeIf { it.primarySocket == SocketSlot.HEAD && !it.isEyeBridgeOverlay }
            } else {
                null
            }
            val mountPin = if (obj.has("mountPin") && !obj.isNull("mountPin")) {
                parseEnumOrNull<TwinPropId>(obj.optString("mountPin", ""))
                    ?.takeIf { it.primarySocket == SocketSlot.MOUNT }
            } else {
                null
            }
            val voice = parseEnumOrDefault(obj.optString("voice", ""), TwinVoiceRegister.TARS_70_DEFAULT)
            val updatedSec = obj.optLong("updatedSec", 0L).coerceAtLeast(0L)

            GooseTwinPersistedState(
                schemaVersion = version,
                vaultSeedHex = seedHex,
                genesisReplayedAtEpochSec = genesisSec,
                lastEvaluatedDayIso = lastEvalDay,
                lifetimeXp = xp,
                level = level,
                activeLineage = lineage,
                activeStage = stage,
                chimeraSecondary = chimera,
                unlockedGearMask = gearMask,
                unlockedSpecimensMask = specMask,
                species = species,
                pinnedHeadOverride = headPin,
                pinnedMountOverride = mountPin,
                voiceRegister = voice,
                updatedEpochSec = updatedSec,
            )
        } catch (_: Exception) {
            null
        }
    }

    fun decodeOrDefault(rawJson: String?): GooseTwinPersistedState =
        rawJson?.let(::decodeOrNull) ?: GooseTwinPersistedState()

    private inline fun <reified T : Enum<T>> parseEnumOrNull(name: String): T? =
        enumValues<T>().firstOrNull { it.name == name }

    private inline fun <reified T : Enum<T>> parseEnumOrDefault(name: String, fallback: T): T =
        parseEnumOrNull<T>(name) ?: fallback
}

/**
 * Store-level protocol activation helper enforcing two N-of-1 invariants across both
 * [InMemoryBiohackStore] and [SqliteBiohackStore]:
 * 1. Strictly monotonic `T-N` / `H-N` identifiers across all stored trials and evidence entries
 *    (never colliding or overwriting an earlier frozen trial).
 * 2. Single-active-trial invariant: any previously active trial is transitioned cleanly to
 *    [ProtocolState.INCONCLUSIVE] (`Superseded by T-N`) before activating the new trial.
 */
object BiohackTrialStoreOps {

    fun nextTrialNumber(store: BiohackStore): Int =
        Nof1ProtocolEngine.nextMonotonicIdNumber(store.listTrials(), store.listEvidence())

    fun activateNewTrial(
        store: BiohackStore,
        nowSec: Long,
        buildTrial: (trialId: String, hypothesisId: String) -> TrialRecord,
    ): TrialRecord {
        val existingTrials = store.listTrials()
        val nextNum = Nof1ProtocolEngine.nextMonotonicIdNumber(existingTrials, store.listEvidence())
        val trialId = "T-$nextNum"
        val hypothesisId = "H-$nextNum"
        val created = buildTrial(trialId, hypothesisId)
        for (prior in existingTrials) {
            if (prior.state.isActiveTrial && prior.protocol.trialId != trialId) {
                store.saveTrial(Nof1ProtocolEngine.supersedeActiveTrial(prior, nowSec, trialId))
            }
        }
        store.saveTrial(created)
        return created
    }
}

/**
 * Pure JSON serializer/deserializer using `org.json` (zero extra Maven dependencies).
 */
object BiohackJsonCodec {

    fun encodeStack(item: StackCompound): String = JSONObject().apply {
        put("id", item.id)
        put("name", item.name)
        put("defaultDoseMg", item.defaultDoseMg)
        put("halfLifeHours", item.halfLifeHours)
        put("timingLabel", item.timingLabel)
        put("active", item.active)
    }.toString()

    fun decodeStack(json: String): StackCompound {
        val o = JSONObject(json)
        return StackCompound(
            id = o.getString("id"),
            name = o.getString("name"),
            defaultDoseMg = o.getDouble("defaultDoseMg"),
            halfLifeHours = o.getDouble("halfLifeHours"),
            timingLabel = o.optString("timingLabel", ""),
            active = o.optBoolean("active", true),
        )
    }

    private inline fun <reified E : Enum<E>> parseEnumOrDefault(raw: String?, default: E): E {
        if (raw.isNullOrBlank()) return default
        return enumValues<E>().firstOrNull { it.name.equals(raw.trim(), ignoreCase = true) } ?: default
    }

    private fun parseDoseUnitStrict(raw: String): DoseUnit {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "DoseUnit must not be blank" }
        val normalized = trimmed.lowercase(Locale.US)
        return when (normalized) {
            "mcg", "ug", "µg" -> DoseUnit.MCG
            "mg" -> DoseUnit.MG
            "g", "gm" -> DoseUnit.G
            "ml" -> DoseUnit.ML
            "iu" -> DoseUnit.IU
            else -> DoseUnit.entries.firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
                ?: throw IllegalArgumentException("Unrecognized DoseUnit: '$raw'")
        }
    }

    private inline fun <reified E : Enum<E>> parseEnumStrict(raw: String, fieldName: String): E {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$fieldName must not be blank" }
        return enumValues<E>().firstOrNull { it.name.equals(trimmed, ignoreCase = true) }
            ?: throw IllegalArgumentException("Unrecognized $fieldName: '$raw'")
    }

    fun encodeDose(d: DoseEvent): String = JSONObject().apply {
        put("id", d.id)
        put("compoundId", d.compoundId)
        put("compoundName", d.compoundName)
        d.stack?.let { stack ->
            put("doseStack", JSONObject().put("name", stack.recipe.name).put("signature", stack.recipe.signature)
                .put("version", stack.version).put("members", JSONArray(stack.memberIds)))
        }
        put("doseMg", d.doseMg)
        put("takenAtEpochSec", d.takenAtEpochSec)
        put("halfLifeHours", d.halfLifeHours)
        if (d.journalQuantity == null) {
            put("doseAmount", d.doseAmount)
            put("doseUnit", d.doseUnit.name)
            put("route", d.route.name)
            put("formulation", d.formulation.name)
            put("fedState", d.fedState.name)
        }
        if (d.scheduleId != null) put("scheduleId", d.scheduleId)
        put("doseUnknown", d.doseUnknown)
        if (d.note.isNotEmpty()) put("note", d.note)
        if (d.overrideHalfLifeHours != null) put("overrideHalfLifeHours", d.overrideHalfLifeHours)
        put("sourceKind", d.sourceKind.name)
        if (d.externalRefId != null) put("externalRefId", d.externalRefId)
        put("userModified", d.userModified)
        d.utcOffsetSeconds?.let { put("utcOffsetSeconds", it) }
        d.journalQuantity?.let { put("journalQuantity", JSONObject().put("amount", it.amount).put("unit", it.unit)) }
    }.toString()

    fun decodeDose(json: String): DoseEvent {
        val o = JSONObject(json)
        val doseMg = o.getDouble("doseMg")
        val doseAmount = if (o.has("doseAmount") && !o.isNull("doseAmount")) {
            o.getDouble("doseAmount")
        } else {
            doseMg
        }
        val doseUnit = if (o.has("doseUnit") && !o.isNull("doseUnit")) {
            DoseUnit.fromCodeOrDefault(o.optString("doseUnit", ""), DoseUnit.MG)
        } else {
            DoseUnit.MG
        }
        val route = parseEnumOrDefault(o.optString("route", ""), Route.ORAL)
        val formulation = parseEnumOrDefault(o.optString("formulation", ""), Formulation.IMMEDIATE_RELEASE)
        val fedState = parseEnumOrDefault(o.optString("fedState", ""), FedState.AUTO)
        val scheduleId = if (o.has("scheduleId") && !o.isNull("scheduleId")) {
            o.optString("scheduleId", "").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val doseUnknown = o.optBoolean("doseUnknown", false)
        val note = o.optString("note", "")
        val overrideHalfLifeHours = if (o.has("overrideHalfLifeHours") && !o.isNull("overrideHalfLifeHours")) {
            o.getDouble("overrideHalfLifeHours").takeIf { it.isFinite() && it > 0.0 }
        } else {
            null
        }
        val sourceKind = DoseSourceKind.fromCodeOrDefault(o.optString("sourceKind", ""), DoseSourceKind.MANUAL)
        val externalRefId = if (o.has("externalRefId") && !o.isNull("externalRefId")) {
            o.optString("externalRefId", "").takeIf { it.isNotBlank() }
        } else {
            null
        }
        val userModified = o.optBoolean("userModified", false)
        return DoseEvent(
            id = o.getString("id"),
            compoundId = o.getString("compoundId"),
            compoundName = o.getString("compoundName"),
            doseMg = doseMg,
            takenAtEpochSec = o.getLong("takenAtEpochSec"),
            halfLifeHours = o.getDouble("halfLifeHours"),
            doseAmount = doseAmount,
            doseUnit = doseUnit,
            route = route,
            formulation = formulation,
            fedState = fedState,
            scheduleId = scheduleId,
            doseUnknown = doseUnknown,
            note = note,
            overrideHalfLifeHours = overrideHalfLifeHours,
            sourceKind = sourceKind,
            externalRefId = externalRefId,
            userModified = userModified,
            stack = o.optJSONObject("doseStack")?.let { group ->
                val members = group.getJSONArray("members")
                DoseStack(StackRecipe(group.getString("name"), group.getString("signature")), group.getInt("version"),
                    (0 until members.length()).map(members::getString)).also { require(o.getString("id") in it.memberIds) }
            },
            utcOffsetSeconds = if (o.isNull("utcOffsetSeconds")) null else o.getInt("utcOffsetSeconds"),
            journalQuantity = o.optJSONObject("journalQuantity")?.let { JournalQuantity(it.getString("amount"), it.getString("unit")) },
        )
    }

    fun encodeDoseNote(n: DoseSessionNote): String = JSONObject().apply {
        put("id", n.id)
        put("doseId", n.doseId)
        put("recordedAtEpochSec", n.recordedAtEpochSec)
        n.mood?.let { put("mood", it.name) }
        n.intensity?.let { put("intensity", it) }
        put("tags", JSONArray(n.tags))
        if (n.text.isNotEmpty()) put("text", n.text)
    }.toString()

    fun decodeDoseNote(json: String): DoseSessionNote {
        val o = JSONObject(json)
        val mood = if (o.has("mood") && !o.isNull("mood")) {
            DoseNoteMood.fromCodeOrNull(o.optString("mood", ""))
        } else {
            null
        }
        val intensity = if (o.has("intensity") && !o.isNull("intensity")) {
            o.getInt("intensity").takeIf { it in 1..5 }
        } else {
            null
        }
        val tagsArr = o.optJSONArray("tags")
        val tags = buildList {
            if (tagsArr != null) {
                for (i in 0 until tagsArr.length()) {
                    val v = tagsArr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        return DoseSessionNote(
            id = o.getString("id"),
            doseId = o.getString("doseId"),
            recordedAtEpochSec = o.getLong("recordedAtEpochSec"),
            mood = mood,
            intensity = intensity,
            tags = tags,
            text = o.optString("text", ""),
        )
    }

    fun encodeFoodSuppression(s: PkFoodSuppression): String = JSONObject().apply {
        put("externalRefId", s.externalRefId)
        put("reason", s.reason)
        put("suppressedAtEpochSec", s.suppressedAtEpochSec)
    }.toString()

    fun decodeFoodSuppression(json: String): PkFoodSuppression {
        val o = JSONObject(json)
        return PkFoodSuppression(
            externalRefId = o.getString("externalRefId"),
            reason = o.getString("reason"),
            suppressedAtEpochSec = o.getLong("suppressedAtEpochSec"),
        )
    }

    private fun encodeTitrationStep(step: TitrationStep): JSONObject = JSONObject().apply {
        put("stepIndex", step.stepIndex)
        put("doseAmount", step.doseQuantity.amount)
        put("doseUnit", step.doseQuantity.unit.name)
        put("intervalHours", step.intervalHours)
        put("durationDays", step.durationDays)
        if (step.label.isNotEmpty()) put("label", step.label)
    }

    private fun decodeTitrationStep(o: JSONObject): TitrationStep = TitrationStep(
        stepIndex = o.getInt("stepIndex"),
        doseQuantity = DoseQuantity(
            amount = o.getDouble("doseAmount"),
            unit = parseDoseUnitStrict(o.getString("doseUnit")),
        ),
        intervalHours = o.getDouble("intervalHours"),
        durationDays = o.getInt("durationDays"),
        label = o.optString("label", ""),
    )

    fun encodeSchedule(s: DoseSchedule): String = JSONObject().apply {
        put("id", s.id)
        put("compoundId", s.compoundId)
        put("startEpochSec", s.startEpochSec)
        put("active", s.active)
        put("route", s.route.name)
        put("formulation", s.formulation.name)
        if (s.note.isNotEmpty()) put("note", s.note)
        put("steps", JSONArray().apply {
            s.steps.sortedBy { it.stepIndex }.forEach { put(encodeTitrationStep(it)) }
        })
    }.toString()

    fun decodeSchedule(json: String): DoseSchedule {
        val o = JSONObject(json)
        val stepsArr = o.optJSONArray("steps")
        val steps = buildList {
            if (stepsArr != null) {
                for (i in 0 until stepsArr.length()) {
                    add(decodeTitrationStep(stepsArr.getJSONObject(i)))
                }
            }
        }
        return BiohackStoreValidation.validateSchedule(
            DoseSchedule(
                id = o.getString("id"),
                compoundId = o.getString("compoundId"),
                startEpochSec = o.getLong("startEpochSec"),
                active = o.optBoolean("active", true),
                steps = steps,
                route = parseEnumOrDefault(o.optString("route", ""), Route.ORAL),
                formulation = parseEnumOrDefault(o.optString("formulation", ""), Formulation.IMMEDIATE_RELEASE),
                note = o.optString("note", ""),
            ),
        )
    }

    fun encodeCompoundOverride(o: PkCompoundOverride): String = JSONObject().apply {
        put("compoundId", o.compoundId.trim().lowercase(Locale.US))
        put("overrideHalfLifeHours", o.overrideHalfLifeHours)
        if (o.note.isNotEmpty()) put("note", o.note)
        put("updatedAtEpochSec", o.updatedAtEpochSec)
    }.toString()

    fun decodeCompoundOverride(json: String): PkCompoundOverride {
        val o = JSONObject(json)
        return BiohackStoreValidation.validateAndNormalizeOverride(
            PkCompoundOverride(
                compoundId = o.getString("compoundId"),
                overrideHalfLifeHours = o.getDouble("overrideHalfLifeHours"),
                note = o.optString("note", ""),
                updatedAtEpochSec = o.optLong("updatedAtEpochSec", 0L),
            ),
        )
    }

    fun encodeCustomCompound(spec: PkCompoundSpec): String = JSONObject().apply {
        put("id", spec.id)
        put("name", spec.name)
        put("category", spec.category.name)
        put("defaultRoute", spec.defaultRoute.name)
        put("defaultFormulation", spec.defaultFormulation.name)
        put("unitFamily", spec.unitFamily.name)
        put("defaultDoseAmount", spec.defaultDose.amount)
        put("defaultDoseUnit", spec.defaultDose.unit.name)
        put("model", encodeKineticModel(spec.model))
        put("provenance", JSONObject().apply {
            put("sourceTier", spec.provenance.sourceTier.name)
            put("citation", spec.provenance.citation)
            spec.provenance.halfLifeRangeHours?.let {
                put("halfLifeRangeStart", it.start)
                put("halfLifeRangeEnd", it.endInclusive)
            }
            spec.provenance.tmaxRangeHours?.let {
                put("tmaxRangeStart", it.start)
                put("tmaxRangeEnd", it.endInclusive)
            }
            put("isProxyKinetic", spec.provenance.isProxyKinetic)
        })
        put("qualitativeNotes", spec.qualitativeNotes)
        put("aliases", JSONArray(spec.aliases.sorted()))
        put("titrationCadence", JSONArray().apply {
            spec.titrationCadence.sortedBy { it.stepIndex }.forEach { put(encodeTitrationStep(it)) }
        })
        spec.bedtimeCautionCanonicalMg?.let { put("bedtimeCautionCanonicalMg", it) }
        spec.bedtimeHighRiskCanonicalMg?.let { put("bedtimeHighRiskCanonicalMg", it) }
        spec.clearanceThresholdCanonical?.let { put("clearanceThresholdCanonical", it) }
    }.toString()

    fun decodeCustomCompound(json: String): PkCompoundSpec {
        val o = JSONObject(json)
        val provObj = o.getJSONObject("provenance")
        val hlRange = if (provObj.has("halfLifeRangeStart") && provObj.has("halfLifeRangeEnd")) {
            provObj.getDouble("halfLifeRangeStart")..provObj.getDouble("halfLifeRangeEnd")
        } else {
            null
        }
        val tmaxRange = if (provObj.has("tmaxRangeStart") && provObj.has("tmaxRangeEnd")) {
            provObj.getDouble("tmaxRangeStart")..provObj.getDouble("tmaxRangeEnd")
        } else {
            null
        }
        val provenance = PkProvenance(
            sourceTier = parseEnumOrDefault(provObj.optString("sourceTier", ""), PkProvenanceTier.USER_CUSTOM),
            citation = provObj.getString("citation"),
            halfLifeRangeHours = hlRange,
            tmaxRangeHours = tmaxRange,
            isProxyKinetic = provObj.optBoolean("isProxyKinetic", false),
        )
        val aliasesArr = o.optJSONArray("aliases")
        val aliases = buildSet {
            if (aliasesArr != null) {
                for (i in 0 until aliasesArr.length()) {
                    val v = aliasesArr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        }
        val cadenceArr = o.optJSONArray("titrationCadence")
        val cadence = buildList {
            if (cadenceArr != null) {
                for (i in 0 until cadenceArr.length()) {
                    add(decodeTitrationStep(cadenceArr.getJSONObject(i)))
                }
            }
        }
        val unit = parseDoseUnitStrict(o.getString("defaultDoseUnit"))
        val unitFamily = if (o.has("unitFamily") && !o.isNull("unitFamily")) {
            parseEnumStrict<UnitFamily>(o.getString("unitFamily"), "unitFamily")
        } else {
            unit.family
        }
        return BiohackStoreValidation.validateCustomCompound(
            PkCompoundSpec(
                id = o.getString("id"),
                name = o.getString("name"),
                category = parseEnumOrDefault(o.optString("category", ""), PkCompoundCategory.CUSTOM),
                defaultRoute = parseEnumOrDefault(o.optString("defaultRoute", ""), Route.ORAL),
                defaultFormulation = parseEnumOrDefault(o.optString("defaultFormulation", ""), Formulation.IMMEDIATE_RELEASE),
                unitFamily = unitFamily,
                defaultDose = DoseQuantity(o.getDouble("defaultDoseAmount"), unit),
                model = decodeKineticModel(o.getJSONObject("model")),
                provenance = provenance,
                qualitativeNotes = o.optString("qualitativeNotes", ""),
                aliases = aliases,
                titrationCadence = cadence,
                bedtimeCautionCanonicalMg = if (o.has("bedtimeCautionCanonicalMg") && !o.isNull("bedtimeCautionCanonicalMg")) {
                    o.getDouble("bedtimeCautionCanonicalMg")
                } else {
                    null
                },
                bedtimeHighRiskCanonicalMg = if (o.has("bedtimeHighRiskCanonicalMg") && !o.isNull("bedtimeHighRiskCanonicalMg")) {
                    o.getDouble("bedtimeHighRiskCanonicalMg")
                } else {
                    null
                },
                clearanceThresholdCanonical = if (o.has("clearanceThresholdCanonical") && !o.isNull("clearanceThresholdCanonical")) {
                    o.getDouble("clearanceThresholdCanonical")
                } else {
                    null
                },
            ),
        )
    }

    private fun encodeKineticModel(model: KineticModel): JSONObject = JSONObject().apply {
        when (model) {
            is KineticModel.Bateman1Comp -> {
                put("type", "BATEMAN_1COMP")
                put("halfLifeHours", model.halfLifeHours)
                put("timeToPeakHours", model.timeToPeakHours)
                put("bioavailability", model.bioavailability)
                model.fedEffect?.let { fe ->
                    put("fedEffect", JSONObject().apply {
                        put("tmaxMultiplier", fe.tmaxMultiplier)
                        put("lagHours", fe.lagHours)
                        if (fe.note.isNotEmpty()) put("note", fe.note)
                    })
                }
                model.typicalIntervalHours?.let { put("typicalIntervalHours", it) }
            }
            is KineticModel.BimodalRelease -> {
                put("type", "BIMODAL_RELEASE")
                put("halfLifeHours", model.halfLifeHours)
                put("irTimeToPeakHours", model.irTimeToPeakHours)
                put("bioavailability", model.bioavailability)
                put("immediateFraction", model.immediateFraction)
                put("erLagHours", model.erLagHours)
                put("erDurationHours", model.erDurationHours)
            }
            is KineticModel.SaturableEthanol -> {
                put("type", "SATURABLE_ETHANOL")
                put("zeroOrderBetaGdLPerHour", model.zeroOrderBetaGdLPerHour)
                put("holfordVmaxGramsPerHourAt70Kg", model.holfordVmaxGramsPerHourAt70Kg)
                put("michaelisKmGdL", model.michaelisKmGdL)
                put("clearThresholdGdL", model.clearThresholdGdL)
            }
            is KineticModel.TissueSaturation -> {
                put("type", "TISSUE_SATURATION")
                put("maintenanceDaysToSaturation", model.maintenanceDaysToSaturation)
                put("loadingDoseGramsPerDay", model.loadingDoseGramsPerDay)
                put("loadingDaysToSaturation", model.loadingDaysToSaturation)
                put("washoutDays", model.washoutDays)
            }
            is KineticModel.HomeostaticIntake -> {
                put("type", "HOMEOSTATIC_INTAKE")
                model.absorptionWindowHours?.let {
                    put("absorptionWindowStart", it.start)
                    put("absorptionWindowEnd", it.endInclusive)
                }
                model.linkedTelemetry?.let { put("linkedTelemetry", it) }
                put("refusalReason", model.refusalReason)
            }
            is KineticModel.TissueStore -> {
                put("type", "TISSUE_STORE")
                put("linkedBiomarkerKey", model.linkedBiomarkerKey)
                put("steadyStateWeeksStart", model.steadyStateWeeks.first)
                put("steadyStateWeeksEnd", model.steadyStateWeeks.last)
                put("washoutDays", model.washoutDays)
                put("refusalReason", model.refusalReason)
            }
            is KineticModel.PhaseEnvelope -> {
                put("type", "PHASE_ENVELOPE")
                put("onsetMinMin", model.onsetMinMin)
                put("onsetMaxMin", model.onsetMaxMin)
                put("comeupMinMin", model.comeupMinMin)
                put("comeupMaxMin", model.comeupMaxMin)
                put("peakMinMin", model.peakMinMin)
                put("peakMaxMin", model.peakMaxMin)
                put("offsetMinMin", model.offsetMinMin)
                put("offsetMaxMin", model.offsetMaxMin)
                put("totalMinMin", model.totalMinMin)
                put("totalMaxMin", model.totalMaxMin)
                put("afterEffectsMinMin", model.afterEffectsMinMin)
                put("afterEffectsMaxMin", model.afterEffectsMaxMin)
            }
        }
    }

    private fun decodeKineticModel(o: JSONObject): KineticModel = when (val type = o.getString("type")) {
        "BATEMAN_1COMP" -> {
            val fedObj = o.optJSONObject("fedEffect")
            val fed = fedObj?.let {
                FedEffectSpec(
                    tmaxMultiplier = it.getDouble("tmaxMultiplier"),
                    lagHours = it.optDouble("lagHours", 0.0),
                    note = it.optString("note", ""),
                )
            }
            val interval = if (o.has("typicalIntervalHours") && !o.isNull("typicalIntervalHours")) {
                o.getDouble("typicalIntervalHours")
            } else {
                null
            }
            KineticModel.Bateman1Comp(
                halfLifeHours = o.getDouble("halfLifeHours"),
                timeToPeakHours = o.getDouble("timeToPeakHours"),
                bioavailability = o.optDouble("bioavailability", 1.0),
                fedEffect = fed,
                typicalIntervalHours = interval,
            )
        }
        "BIMODAL_RELEASE" -> KineticModel.BimodalRelease(
            halfLifeHours = o.getDouble("halfLifeHours"),
            irTimeToPeakHours = o.getDouble("irTimeToPeakHours"),
            bioavailability = o.getDouble("bioavailability"),
            immediateFraction = o.getDouble("immediateFraction"),
            erLagHours = o.getDouble("erLagHours"),
            erDurationHours = o.getDouble("erDurationHours"),
        )
        "SATURABLE_ETHANOL" -> KineticModel.SaturableEthanol(
            zeroOrderBetaGdLPerHour = o.optDouble("zeroOrderBetaGdLPerHour", 0.015),
            holfordVmaxGramsPerHourAt70Kg = o.optDouble("holfordVmaxGramsPerHourAt70Kg", 8.5),
            michaelisKmGdL = o.optDouble("michaelisKmGdL", 0.009),
            clearThresholdGdL = o.optDouble("clearThresholdGdL", 0.005),
        )
        "TISSUE_SATURATION" -> KineticModel.TissueSaturation(
            maintenanceDaysToSaturation = o.getInt("maintenanceDaysToSaturation"),
            loadingDoseGramsPerDay = o.getDouble("loadingDoseGramsPerDay"),
            loadingDaysToSaturation = o.getInt("loadingDaysToSaturation"),
            washoutDays = o.getInt("washoutDays"),
        )
        "HOMEOSTATIC_INTAKE" -> {
            val win = if (o.has("absorptionWindowStart") && o.has("absorptionWindowEnd")) {
                o.getDouble("absorptionWindowStart")..o.getDouble("absorptionWindowEnd")
            } else {
                null
            }
            val linked = if (o.has("linkedTelemetry") && !o.isNull("linkedTelemetry")) {
                o.optString("linkedTelemetry", "").takeIf { it.isNotBlank() }
            } else {
                null
            }
            KineticModel.HomeostaticIntake(
                absorptionWindowHours = win,
                linkedTelemetry = linked,
                refusalReason = o.optString(
                    "refusalReason",
                    "Homeostatically clamped by renal regulation; no acute plasma exponential decay curve.",
                ),
            )
        }
        "TISSUE_STORE" -> KineticModel.TissueStore(
            linkedBiomarkerKey = o.getString("linkedBiomarkerKey"),
            steadyStateWeeks = o.getInt("steadyStateWeeksStart")..o.getInt("steadyStateWeeksEnd"),
            washoutDays = o.getInt("washoutDays"),
            refusalReason = o.optString(
                "refusalReason",
                "Tissue-stored micronutrient; tracked by adherence and serum/RBC biomarker panels rather than acute plasma decay.",
            ),
        )
        "PHASE_ENVELOPE" -> KineticModel.PhaseEnvelope(
            onsetMinMin = o.getDouble("onsetMinMin"),
            onsetMaxMin = o.getDouble("onsetMaxMin"),
            comeupMinMin = o.getDouble("comeupMinMin"),
            comeupMaxMin = o.getDouble("comeupMaxMin"),
            peakMinMin = o.getDouble("peakMinMin"),
            peakMaxMin = o.getDouble("peakMaxMin"),
            offsetMinMin = o.getDouble("offsetMinMin"),
            offsetMaxMin = o.getDouble("offsetMaxMin"),
            totalMinMin = o.getDouble("totalMinMin"),
            totalMaxMin = o.getDouble("totalMaxMin"),
            afterEffectsMinMin = o.optDouble("afterEffectsMinMin", 0.0),
            afterEffectsMaxMin = o.optDouble("afterEffectsMaxMin", 0.0),
        )
        else -> throw IllegalArgumentException("Unsupported KineticModel type: $type")
    }

    fun encodeMetabolic(log: MetabolicDayLog): String = JSONObject().apply {
        put("date", log.date)
        if (log.lastMealEpochSec != null) put("lastMealEpochSec", log.lastMealEpochSec)
        if (log.bedtimeEpochSec != null) put("bedtimeEpochSec", log.bedtimeEpochSec)
        put("alcoholUnits", log.alcoholUnits)
        put("electrolytesMg", log.electrolytesMg)
        if (log.rhrNadirOffsetHours != null) put("rhrNadirOffsetHours", log.rhrNadirOffsetHours)
        put("confounders", JSONArray(log.confounders.map { it.name }))
        if (log.notes.isNotBlank()) put("notes", log.notes)
    }.toString()

    fun decodeMetabolic(json: String): MetabolicDayLog {
        val o = JSONObject(json)
        val confArr = o.optJSONArray("confounders")
        val confounders = buildSet {
            if (confArr != null) {
                for (i in 0 until confArr.length()) {
                    runCatching { ConfounderType.valueOf(confArr.getString(i)) }.getOrNull()?.let(::add)
                }
            }
        }
        return MetabolicDayLog(
            date = o.getString("date"),
            lastMealEpochSec = if (o.has("lastMealEpochSec")) o.getLong("lastMealEpochSec") else null,
            bedtimeEpochSec = if (o.has("bedtimeEpochSec")) o.getLong("bedtimeEpochSec") else null,
            alcoholUnits = o.optDouble("alcoholUnits", 0.0),
            electrolytesMg = o.optDouble("electrolytesMg", 0.0),
            rhrNadirOffsetHours = if (o.has("rhrNadirOffsetHours")) o.getDouble("rhrNadirOffsetHours") else null,
            confounders = confounders,
            notes = o.optString("notes", ""),
        )
    }

    fun encodeBootstrap(r: BlockBootstrapResult): JSONObject = JSONObject().apply {
        put("metric", r.metric.name)
        put("pointEstimate", r.pointEstimate)
        put("ciLower95", r.ciLower95)
        put("ciUpper95", r.ciUpper95)
        put("baselineMeanResidual", r.baselineMeanResidual)
        put("activeMeanResidual", r.activeMeanResidual)
        put("baselineCount", r.baselineCount)
        put("activeCount", r.activeCount)
        put("blockLengthDays", r.blockLengthDays)
        put("bootstrapIterations", r.bootstrapIterations)
        put("practicalThreshold", r.practicalThreshold)
    }

    fun decodeBootstrap(o: JSONObject): BlockBootstrapResult = BlockBootstrapResult(
        metric = PrimaryMetric.valueOf(o.getString("metric")),
        pointEstimate = o.getDouble("pointEstimate"),
        ciLower95 = o.getDouble("ciLower95"),
        ciUpper95 = o.getDouble("ciUpper95"),
        baselineMeanResidual = o.getDouble("baselineMeanResidual"),
        activeMeanResidual = o.getDouble("activeMeanResidual"),
        baselineCount = o.getInt("baselineCount"),
        activeCount = o.getInt("activeCount"),
        blockLengthDays = o.getInt("blockLengthDays"),
        bootstrapIterations = o.getInt("bootstrapIterations"),
        practicalThreshold = o.getDouble("practicalThreshold"),
    )

    fun encodeEvidence(e: EvidenceEntry): String = encodeEvidenceObj(e).toString()

    private fun encodeEvidenceObj(e: EvidenceEntry): JSONObject = JSONObject().apply {
        put("evidenceId", e.evidenceId)
        put("trialId", e.trialId)
        put("hypothesisId", e.hypothesisId)
        put("compound", e.compound)
        put("doseMg", e.doseMg)
        put("primaryMetric", e.primaryMetric.name)
        put("expectedDirection", e.expectedDirection.name)
        put("verdict", e.verdict.name)
        put("effect", encodeBootstrap(e.effect))
        put("adherencePct", e.adherencePct)
        put("confounderOverlapPct", e.confounderOverlapPct)
        put("observedConfounders", JSONArray(e.observedConfounders.map { it.name }))
        put("washoutCleanDays", e.washoutCleanDays)
        put("auditedAtEpochSec", e.auditedAtEpochSec)
        put("rationale", e.rationale)
        put("singleBlockWarning", e.singleBlockWarning)
        put("requiresCrossover", e.requiresCrossover)
    }

    fun decodeEvidence(json: String): EvidenceEntry = decodeEvidenceObj(JSONObject(json))

    private fun decodeEvidenceObj(o: JSONObject): EvidenceEntry {
        val confArr = o.optJSONArray("observedConfounders")
        val confounders = buildSet {
            if (confArr != null) {
                for (i in 0 until confArr.length()) {
                    runCatching { ConfounderType.valueOf(confArr.getString(i)) }.getOrNull()?.let(::add)
                }
            }
        }
        val singleBlock = o.optBoolean("singleBlockWarning", false)
        return EvidenceEntry(
            evidenceId = o.getString("evidenceId"),
            trialId = o.getString("trialId"),
            hypothesisId = o.getString("hypothesisId"),
            compound = o.getString("compound"),
            doseMg = o.getDouble("doseMg"),
            primaryMetric = PrimaryMetric.valueOf(o.getString("primaryMetric")),
            expectedDirection = EffectDirection.valueOf(o.getString("expectedDirection")),
            verdict = ProtocolState.valueOf(o.getString("verdict")),
            effect = decodeBootstrap(o.getJSONObject("effect")),
            adherencePct = o.getDouble("adherencePct"),
            confounderOverlapPct = o.getDouble("confounderOverlapPct"),
            observedConfounders = confounders,
            washoutCleanDays = o.getInt("washoutCleanDays"),
            auditedAtEpochSec = o.getLong("auditedAtEpochSec"),
            rationale = o.optString("rationale", ""),
            singleBlockWarning = singleBlock,
            requiresCrossover = o.optBoolean("requiresCrossover", singleBlock),
        )
    }

    fun encodeTrial(t: TrialRecord): String = JSONObject().apply {
        val p = t.protocol
        put("protocol", JSONObject().apply {
            put("trialId", p.trialId)
            put("hypothesisId", p.hypothesisId)
            put("hypothesisStatement", p.hypothesisStatement)
            put("competingHypothesis", p.competingHypothesis)
            put("compound", p.compound)
            put("doseMg", p.doseMg)
            put("timingRule", p.timingRule)
            put("primaryMetric", p.primaryMetric.name)
            put("expectedDirection", p.expectedDirection.name)
            put("baselineDaysRequired", p.baselineDaysRequired)
            put("activeDaysRequired", p.activeDaysRequired)
            put("washoutDays", p.washoutDays)
            put("minAdherencePct", p.minAdherencePct)
            put("maxConfounderOverlapPct", p.maxConfounderOverlapPct)
            put("frozenAtEpochSec", p.frozenAtEpochSec)
            put("notes", p.notes)
            put("crossoverBlocks", p.crossoverBlocks)
        })
        put("state", t.state.name)
        put("baselineObservations", encodeObsList(t.baselineObservations))
        put("activeObservations", encodeObsList(t.activeObservations))
        put("washoutObservations", encodeObsList(t.washoutObservations))
        put("washoutBreachCount", t.washoutBreachCount)
        t.evidence?.let { put("evidence", encodeEvidenceObj(it)) }
        put("transitions", JSONArray().apply {
            t.transitions.forEach { tr ->
                put(JSONObject().apply {
                    put("from", tr.from.name)
                    put("to", tr.to.name)
                    put("timestampSec", tr.timestampSec)
                    put("note", tr.note)
                })
            }
        })
    }.toString()

    fun decodeTrial(json: String): TrialRecord {
        val o = JSONObject(json)
        val po = o.getJSONObject("protocol")
        val protocol = FrozenTrialProtocol(
            trialId = po.getString("trialId"),
            hypothesisId = po.getString("hypothesisId"),
            hypothesisStatement = po.optString("hypothesisStatement", ""),
            competingHypothesis = po.optString("competingHypothesis", ""),
            compound = po.getString("compound"),
            doseMg = po.getDouble("doseMg"),
            timingRule = po.optString("timingRule", ""),
            primaryMetric = PrimaryMetric.valueOf(po.getString("primaryMetric")),
            expectedDirection = EffectDirection.valueOf(po.getString("expectedDirection")),
            baselineDaysRequired = po.getInt("baselineDaysRequired"),
            activeDaysRequired = po.getInt("activeDaysRequired"),
            washoutDays = po.getInt("washoutDays"),
            minAdherencePct = po.getDouble("minAdherencePct"),
            maxConfounderOverlapPct = po.getDouble("maxConfounderOverlapPct"),
            frozenAtEpochSec = po.getLong("frozenAtEpochSec"),
            notes = po.optString("notes", ""),
            crossoverBlocks = po.optInt("crossoverBlocks", 1),
        )
        val transitionsArr = o.optJSONArray("transitions")
        val transitions = buildList {
            if (transitionsArr != null) {
                for (i in 0 until transitionsArr.length()) {
                    val tr = transitionsArr.getJSONObject(i)
                    add(
                        ProtocolTransition(
                            from = ProtocolState.valueOf(tr.getString("from")),
                            to = ProtocolState.valueOf(tr.getString("to")),
                            timestampSec = tr.getLong("timestampSec"),
                            note = tr.optString("note", ""),
                        ),
                    )
                }
            }
        }
        return TrialRecord(
            protocol = protocol,
            state = ProtocolState.valueOf(o.getString("state")),
            baselineObservations = decodeObsList(o.optJSONArray("baselineObservations")),
            activeObservations = decodeObsList(o.optJSONArray("activeObservations")),
            washoutObservations = decodeObsList(o.optJSONArray("washoutObservations")),
            washoutBreachCount = o.optInt("washoutBreachCount", 0),
            evidence = if (o.has("evidence")) decodeEvidenceObj(o.getJSONObject("evidence")) else null,
            transitions = transitions,
        )
    }

    fun encodeSailing(s: StoredSailingSession): String = JSONObject().apply {
        val r = s.report
        put("sessionId", r.sessionId)
        put("title", r.title)
        put("startedAtSec", r.startedAtSec)
        put("durationSec", r.durationSec)
        put("avgHr", r.avgHr)
        put("peakHr", r.peakHr)
        put("zoneMinutes", JSONObject().apply { r.zoneMinutes.forEach { (k, v) -> put(k.toString(), v) } })
        put("isometricZ1Z2BasePct", r.isometricZ1Z2BasePct)
        put("anaerobicZ4Z5Pct", r.anaerobicZ4Z5Pct)
        put("tackBursts", JSONArray().apply {
            r.tackBursts.forEach { b ->
                put(JSONObject().apply {
                    put("startSec", b.startSec)
                    put("endSec", b.endSec)
                    put("durationSec", b.durationSec)
                    put("peakHr", b.peakHr)
                    put("avgHr", b.avgHr)
                })
            }
        })
        if (r.peakBurstHr != null) put("peakBurstHr", r.peakBurstHr)
        put("firstWindowBaselineHr", r.firstWindowBaselineHr)
        put("finalWindowBaselineHr", r.finalWindowBaselineHr)
        put("cardiacDriftPct", r.cardiacDriftPct)
        put("driftSeverity", r.driftSeverity.name)
        put("estimatedFluidLossLiters", r.estimatedFluidLossLiters)
        put("estimatedSodiumLossMg", r.estimatedSodiumLossMg)
        put("sessionLoadScore", r.sessionLoadScore)
        if (r.acuteLoad7d != null) put("acuteLoad7d", r.acuteLoad7d)
        if (r.chronicLoad28d != null) put("chronicLoad28d", r.chronicLoad28d)
        if (r.acwr != null) put("acwr", r.acwr)
        put("acwrBand", r.acwrBand.name)
        if (r.distanceNm != null) put("distanceNm", r.distanceNm)
        if (r.avgSpeedKnots != null) put("avgSpeedKnots", r.avgSpeedKnots)
        if (r.maxSpeedKnots != null) put("maxSpeedKnots", r.maxSpeedKnots)
        put("hrProfilePreviewBpm", JSONArray(s.hrProfilePreviewBpm))
    }.toString()

    fun decodeSailing(json: String): StoredSailingSession {
        val o = JSONObject(json)
        val zmObj = o.getJSONObject("zoneMinutes")
        val zoneMinutes = (1..5).associateWith { z -> zmObj.optDouble(z.toString(), 0.0) }
        val burstsArr = o.optJSONArray("tackBursts")
        val bursts = buildList {
            if (burstsArr != null) {
                for (i in 0 until burstsArr.length()) {
                    val b = burstsArr.getJSONObject(i)
                    add(
                        TackBurstEvent(
                            startSec = b.getLong("startSec"),
                            endSec = b.getLong("endSec"),
                            durationSec = b.getLong("durationSec"),
                            peakHr = b.getDouble("peakHr"),
                            avgHr = b.getDouble("avgHr"),
                        ),
                    )
                }
            }
        }
        val previewArr = o.optJSONArray("hrProfilePreviewBpm")
        val preview = buildList {
            if (previewArr != null) {
                for (i in 0 until previewArr.length()) add(previewArr.getDouble(i))
            }
        }
        val report = SailingSessionReport(
            sessionId = o.getString("sessionId"),
            title = o.getString("title"),
            startedAtSec = o.getLong("startedAtSec"),
            durationSec = o.getLong("durationSec"),
            avgHr = o.getDouble("avgHr"),
            peakHr = o.getDouble("peakHr"),
            zoneMinutes = zoneMinutes,
            isometricZ1Z2BasePct = o.getDouble("isometricZ1Z2BasePct"),
            anaerobicZ4Z5Pct = o.getDouble("anaerobicZ4Z5Pct"),
            tackBursts = bursts,
            peakBurstHr = if (o.has("peakBurstHr")) o.getDouble("peakBurstHr") else null,
            firstWindowBaselineHr = o.getDouble("firstWindowBaselineHr"),
            finalWindowBaselineHr = o.getDouble("finalWindowBaselineHr"),
            cardiacDriftPct = o.getDouble("cardiacDriftPct"),
            driftSeverity = CardiacDriftSeverity.valueOf(o.getString("driftSeverity")),
            estimatedFluidLossLiters = o.getDouble("estimatedFluidLossLiters"),
            estimatedSodiumLossMg = o.getDouble("estimatedSodiumLossMg"),
            sessionLoadScore = o.getDouble("sessionLoadScore"),
            acuteLoad7d = if (o.has("acuteLoad7d")) o.getDouble("acuteLoad7d") else null,
            chronicLoad28d = if (o.has("chronicLoad28d")) o.getDouble("chronicLoad28d") else null,
            acwr = if (o.has("acwr")) o.getDouble("acwr") else null,
            acwrBand = AcwrBand.valueOf(o.getString("acwrBand")),
            distanceNm = if (o.has("distanceNm")) o.getDouble("distanceNm") else null,
            avgSpeedKnots = if (o.has("avgSpeedKnots")) o.getDouble("avgSpeedKnots") else null,
            maxSpeedKnots = if (o.has("maxSpeedKnots")) o.getDouble("maxSpeedKnots") else null,
        )
        return StoredSailingSession(report = report, hrProfilePreviewBpm = preview)
    }

    fun encodePanel(p: BiomarkerPanel): String = JSONObject().apply {
        put("panelId", p.panelId)
        put("date", p.date)
        put("labName", p.labName)
        put("readings", JSONArray().apply {
            p.readings.forEach { r ->
                put(JSONObject().apply {
                    put("markerKey", r.markerKey)
                    put("displayName", r.displayName)
                    put("value", r.value)
                    put("unit", r.unit)
                    put("date", r.date)
                    put("labName", r.labName)
                    put("qualifier", r.qualifier)
                })
            }
        })
    }.toString()

    fun decodePanel(json: String): BiomarkerPanel {
        val o = JSONObject(json)
        val arr = o.optJSONArray("readings")
        val readings = buildList {
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val r = arr.getJSONObject(i)
                    add(
                        BiomarkerReading(
                            markerKey = r.getString("markerKey"),
                            displayName = r.getString("displayName"),
                            value = r.getDouble("value"),
                            unit = r.optString("unit", ""),
                            date = r.getString("date"),
                            labName = r.optString("labName", ""),
                            qualifier = r.optString("qualifier", ""),
                        ),
                    )
                }
            }
        }
        return BiomarkerPanel(
            panelId = o.getString("panelId"),
            date = o.getString("date"),
            labName = o.optString("labName", "Local Lab Panel"),
            readings = readings,
        )
    }

    private fun encodeObsList(list: List<DailyTrialObservation>): JSONArray = JSONArray().apply {
        list.forEach { obs ->
            put(JSONObject().apply {
                put("date", obs.date)
                put("metricValue", obs.metricValue)
                if (obs.doseTaken != null) put("doseTaken", obs.doseTaken)
                put("confounders", JSONArray(obs.confounders.map { it.name }))
            })
        }
    }

    private fun decodeObsList(arr: JSONArray?): List<DailyTrialObservation> {
        if (arr == null) return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val confArr = o.optJSONArray("confounders")
                val confs = buildSet {
                    if (confArr != null) {
                        for (j in 0 until confArr.length()) {
                            runCatching { ConfounderType.valueOf(confArr.getString(j)) }.getOrNull()?.let(::add)
                        }
                    }
                }
                add(
                    DailyTrialObservation(
                        date = o.getString("date"),
                        metricValue = o.getDouble("metricValue"),
                        doseTaken = if (o.has("doseTaken")) o.getBoolean("doseTaken") else null,
                        confounders = confs,
                    ),
                )
            }
        }
    }

    fun encodePreset(preset: PkPreset): String = JSONObject().apply {
        put("id", preset.id)
        put("compoundId", preset.compoundId)
        put("label", preset.label)
        put("mode", preset.mode.name)
        if (preset.unitStrengthMg != null) put("unitStrengthMg", preset.unitStrengthMg)
        if (preset.vialMg != null) put("vialMg", preset.vialMg)
        if (preset.diluentMl != null) put("diluentMl", preset.diluentMl)
        put("defaultCountOrDose", preset.defaultCountOrDose)
        put("unit", preset.unit.name)
        put("createdAtEpochSec", preset.createdAtEpochSec)
    }.toString()

    fun decodePreset(json: String): PkPreset {
        val o = JSONObject(json)
        return PkPreset(
            id = o.getString("id"),
            compoundId = o.getString("compoundId"),
            label = o.getString("label"),
            mode = PkPresetMode.fromCodeOrDefault(o.optString("mode", null)),
            unitStrengthMg = if (o.has("unitStrengthMg") && !o.isNull("unitStrengthMg")) o.getDouble("unitStrengthMg") else null,
            vialMg = if (o.has("vialMg") && !o.isNull("vialMg")) o.getDouble("vialMg") else null,
            diluentMl = if (o.has("diluentMl") && !o.isNull("diluentMl")) o.getDouble("diluentMl") else null,
            defaultCountOrDose = o.getDouble("defaultCountOrDose"),
            unit = DoseUnit.fromCodeOrDefault(o.optString("unit", "MG")),
            createdAtEpochSec = o.optLong("createdAtEpochSec", 0L),
        )
    }

    fun encodeInventory(item: PkInventoryItem): String = JSONObject().apply {
        put("compoundId", item.compoundId)
        put("unitLabel", item.unitLabel)
        put("remainingAmount", item.remainingAmount)
        put("lowThreshold", item.lowThreshold)
        put("updatedAtEpochSec", item.updatedAtEpochSec)
    }.toString()

    fun decodeInventory(json: String): PkInventoryItem {
        val o = JSONObject(json)
        return PkInventoryItem(
            compoundId = o.getString("compoundId"),
            unitLabel = o.getString("unitLabel"),
            remainingAmount = o.getDouble("remainingAmount"),
            lowThreshold = o.optDouble("lowThreshold", 0.0),
            updatedAtEpochSec = o.optLong("updatedAtEpochSec", 0L),
        )
    }

    // ── Deterministic Offline Biohack Vault Snapshot Codec (Item #24 + RC-H9 v2 + RC-H10 v3 + RC-H10.1 v4) ──

    const val BACKUP_FORMAT_V1 = "goose-biohack-vault-v1"
    const val BACKUP_FORMAT_V2 = "goose-biohack-vault-v2"
    const val BACKUP_FORMAT_V3 = "goose-biohack-vault-v3"
    const val BACKUP_FORMAT_V4 = "goose-biohack-vault-v4"
    const val BACKUP_FORMAT = "goose-biohack-vault-v5"
    const val BACKUP_SCHEMA_VERSION_V1 = 1
    const val BACKUP_SCHEMA_VERSION_V2 = 2
    const val BACKUP_SCHEMA_VERSION_V3 = 3
    const val BACKUP_SCHEMA_VERSION = 5

    internal data class ParsedBiohackVault(
        val schemaVersion: Int,
        val exportedAtMs: Long,
        val stack: List<StackCompound>,
        val doses: List<DoseEvent>,
        val protocols: List<TrialRecord>,
        val observationCount: Int,
        val evidenceLedger: List<EvidenceEntry>,
        val metabolicLogs: List<MetabolicDayLog>,
        val sailingSessions: List<StoredSailingSession>,
        val biomarkerPanels: List<BiomarkerPanel>,
        val schedules: List<DoseSchedule> = emptyList(),
        val customCompounds: List<PkCompoundSpec> = emptyList(),
        val compoundOverrides: List<PkCompoundOverride> = emptyList(),
        val doseNotes: List<DoseSessionNote> = emptyList(),
        val foodSuppressions: List<PkFoodSuppression> = emptyList(),
        val presets: List<PkPreset> = emptyList(),
        val inventory: List<PkInventoryItem> = emptyList(),
        val captures: List<DoseCaptureRecord> = emptyList(),
        val rawDoses: Map<String, String> = emptyMap(),
        val recoveries: Map<String, String> = emptyMap(),
    )

    fun exportVaultJson(
        nowMs: Long,
        stack: List<StackCompound>,
        doses: List<DoseEvent>,
        protocols: List<TrialRecord>,
        evidenceLedger: List<EvidenceEntry>,
        metabolicLogs: List<MetabolicDayLog>,
        sailingSessions: List<StoredSailingSession>,
        biomarkerPanels: List<BiomarkerPanel>,
        schedules: List<DoseSchedule> = emptyList(),
        customCompounds: List<PkCompoundSpec> = emptyList(),
        compoundOverrides: List<PkCompoundOverride> = emptyList(),
        doseNotes: List<DoseSessionNote> = emptyList(),
        foodSuppressions: List<PkFoodSuppression> = emptyList(),
        presets: List<PkPreset> = emptyList(),
        inventory: List<PkInventoryItem> = emptyList(),
        capturePayloads: List<JSONObject> = emptyList(),
        rawDoses: Map<String, String> = emptyMap(),
        recoveries: Map<String, String> = emptyMap(),
    ): String {
        val sortedStack = stack.sortedBy { it.id }
        val sortedDoses = doses.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
        val sortedProtocols = protocols.sortedBy { it.protocol.trialId }
        val sortedEvidence = evidenceLedger.sortedBy { it.evidenceId }
        val sortedMetabolic = metabolicLogs.sortedBy { it.date }
        val sortedSailing = sailingSessions.sortedBy { it.report.sessionId }
        val sortedPanels = biomarkerPanels.sortedWith(compareBy<BiomarkerPanel> { it.date }.thenBy { it.panelId })
        val sortedSchedules = schedules.sortedBy { it.id }
        val sortedCustomCompounds = customCompounds.sortedBy { it.id }
        val sortedOverrides = compoundOverrides.sortedBy { it.compoundId }
        val sortedDoseNotes = doseNotes.sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
        val sortedSuppressions = foodSuppressions.sortedBy { it.externalRefId }
        val sortedPresets = presets.sortedWith(compareBy<PkPreset> { it.compoundId }.thenBy { it.createdAtEpochSec }.thenBy { it.id })
        val sortedInventory = inventory.sortedBy { it.compoundId }

        val observationsArr = JSONArray().apply {
            sortedProtocols.forEach { t ->
                fun appendPhase(phase: String, obsList: List<DailyTrialObservation>) {
                    obsList.sortedBy { it.date }.forEach { obs ->
                        put(
                            JSONObject().apply {
                                put("trialId", t.protocol.trialId)
                                put("phase", phase)
                                put("date", obs.date)
                                put("metricValue", obs.metricValue)
                                if (obs.doseTaken != null) put("doseTaken", obs.doseTaken)
                                put("confounders", JSONArray(obs.confounders.map { it.name }.sorted()))
                            },
                        )
                    }
                }
                appendPhase("BASELINE", t.baselineObservations)
                appendPhase("ACTIVE", t.activeObservations)
                appendPhase("WASHOUT", t.washoutObservations)
            }
        }

        val payload = JSONObject().apply {
            put("stack", JSONArray().apply { sortedStack.forEach { put(JSONObject(encodeStack(it))) } })
            put("doses", JSONArray().apply { sortedDoses.forEach { put(JSONObject(rawDoses[it.id] ?: encodeDose(it))) } })
            put("protocols", JSONArray().apply { sortedProtocols.forEach { put(JSONObject(encodeTrial(it))) } })
            put("observations", observationsArr)
            put("evidenceLedger", JSONArray().apply { sortedEvidence.forEach { put(JSONObject(encodeEvidence(it))) } })
            put("metabolicLogs", JSONArray().apply { sortedMetabolic.forEach { put(JSONObject(encodeMetabolic(it))) } })
            put("sailingSessions", JSONArray().apply { sortedSailing.forEach { put(JSONObject(encodeSailing(it))) } })
            put("biomarkerPanels", JSONArray().apply { sortedPanels.forEach { put(JSONObject(encodePanel(it))) } })
            put("schedules", JSONArray().apply { sortedSchedules.forEach { put(JSONObject(encodeSchedule(it))) } })
            put("customCompounds", JSONArray().apply { sortedCustomCompounds.forEach { put(JSONObject(encodeCustomCompound(it))) } })
            put("compoundOverrides", JSONArray().apply { sortedOverrides.forEach { put(JSONObject(encodeCompoundOverride(it))) } })
            put("doseNotes", JSONArray().apply { sortedDoseNotes.forEach { put(JSONObject(encodeDoseNote(it))) } })
            put("foodSuppressions", JSONArray().apply { sortedSuppressions.forEach { put(JSONObject(encodeFoodSuppression(it))) } })
            put("presets", JSONArray().apply { sortedPresets.forEach { put(JSONObject(encodePreset(it))) } })
            put("doseCaptures", JSONArray(capturePayloads))
            put("recoveries", JSONObject(recoveries))
            put("inventory", JSONArray().apply { sortedInventory.forEach { put(JSONObject(encodeInventory(it))) } })
        }

        val canonicalPayload = canonicalizeJsonValue(payload)
        val sha256 = sha256Hex(canonicalPayload)

        val sb = StringBuilder(canonicalPayload.length + 256)
        sb.append("{\n")
        sb.append("  \"format\": ").append(jsonQuote(BACKUP_FORMAT)).append(",\n")
        sb.append("  \"schemaVersion\": ").append(BACKUP_SCHEMA_VERSION).append(",\n")
        sb.append("  \"exportedAtMs\": ").append(nowMs).append(",\n")
        sb.append("  \"sha256\": ").append(jsonQuote(sha256)).append(",\n")
        sb.append("  \"payload\": ").append(canonicalPayload).append('\n')
        sb.append("}\n")
        return sb.toString()
    }

    internal fun parseAndVerifyVaultJson(json: String): ParsedBiohackVault {
        if (json.isBlank()) {
            throw BiohackBackupException("Biohack vault JSON is empty")
        }
        val root = try {
            JSONObject(json)
        } catch (e: Exception) {
            throw BiohackBackupException("Malformed Biohack vault JSON: ${e.message}", e)
        }

        val format = root.optString("format", "")
        if (format.isNotEmpty() &&
            format != BACKUP_FORMAT_V1 &&
            format != BACKUP_FORMAT_V2 &&
            format != BACKUP_FORMAT_V3 &&
            format != BACKUP_FORMAT_V4 &&
            format != BACKUP_FORMAT
        ) {
            throw BiohackBackupException("Unsupported Biohack vault format: '$format'")
        }
        if (!root.has("schemaVersion")) {
            throw BiohackBackupException("Biohack vault missing required field: schemaVersion")
        }
        val schemaVersion = try {
            root.getInt("schemaVersion")
        } catch (e: Exception) {
            throw BiohackBackupException("Invalid Biohack vault schemaVersion", e)
        }
        if (schemaVersion != BACKUP_SCHEMA_VERSION_V1 &&
            schemaVersion != BACKUP_SCHEMA_VERSION_V2 &&
            schemaVersion != BACKUP_SCHEMA_VERSION_V3 &&
            schemaVersion != 4 &&
            schemaVersion != BACKUP_SCHEMA_VERSION
        ) {
            throw BiohackBackupException("Unsupported Biohack vault schemaVersion: $schemaVersion")
        }
        val exportedAtMs = try {
            root.getLong("exportedAtMs")
        } catch (e: Exception) {
            throw BiohackBackupException("Biohack vault missing or invalid exportedAtMs", e)
        }
        val expectedSha = root.optString("sha256", "").lowercase(Locale.US)
        if (expectedSha.length != 64 || !expectedSha.all { it in '0'..'9' || it in 'a'..'f' }) {
            throw BiohackBackupException("Biohack vault missing or malformed sha256 checksum")
        }
        val payload = root.optJSONObject("payload")
            ?: throw BiohackBackupException("Biohack vault missing payload object")

        val actualSha = sha256Hex(canonicalizeJsonValue(payload))
        if (!constantTimeEquals(expectedSha, actualSha)) {
            throw BiohackBackupException(
                "Biohack vault checksum mismatch (expected $expectedSha, got $actualSha): file may be tampered or corrupted",
            )
        }

        return try {
            val stack = decodeArray(payload.optJSONArray("stack")) { decodeStack(it.toString()) }
            val rawDoses = decodeArray(payload.optJSONArray("doses")) { it.getString("id") to it.toString() }
            val doses = rawDoses.map { decodeDose(it.second) }
            val captures = if (schemaVersion >= 5) decodeArray(payload.getJSONArray("doseCaptures"), DoseCaptureRecord::decode) else emptyList()
            require(rawDoses.map { it.first }.distinct().size == doses.size) { "Duplicate dose ID" }
            require(captures.distinctBy { it.original.id }.size == captures.size) { "Duplicate capture ID" }
            val liveIds = rawDoses.map { it.first }.toSet()
            require(captures.all { (it.original.id in liveIds) == (it.retirement == null) }) { "Capture and journal disagree" }
            val originals = captures.associate { it.original.id to it.original.stack }
            require(doses.all { originals[it.id] == it.stack }) { "Stack and journal disagree" }
            for (group in originals.values.filterNotNull().distinct()) {
                require(group.memberIds.all { originals[it] == group }) { "A stack member is missing from the backup." }
            }
            val protocols = decodeArray(payload.optJSONArray("protocols")) { decodeTrial(it.toString()) }
            val obsArr = payload.optJSONArray("observations") ?: payload.optJSONArray("dailyLogs")
            val obsCount = obsArr?.length()
                ?: protocols.sumOf {
                    it.baselineObservations.size + it.activeObservations.size + it.washoutObservations.size
                }
            val evidence = decodeArray(payload.optJSONArray("evidenceLedger")) { decodeEvidence(it.toString()) }
            val metabolic = decodeArray(payload.optJSONArray("metabolicLogs")) { decodeMetabolic(it.toString()) }
            val sailing = decodeArray(payload.optJSONArray("sailingSessions")) { decodeSailing(it.toString()) }
            val panels = decodeArray(payload.optJSONArray("biomarkerPanels")) { decodePanel(it.toString()) }
            val customCompounds = decodeArray(payload.optJSONArray("customCompounds")) { decodeCustomCompound(it.toString()) }
            val schedules = decodeArray(payload.optJSONArray("schedules")) {
                BiohackStoreValidation.validateSchedule(decodeSchedule(it.toString()), customCompounds)
            }
            val compoundOverrides = decodeArray(payload.optJSONArray("compoundOverrides")) {
                BiohackStoreValidation.validateAndNormalizeOverride(decodeCompoundOverride(it.toString()), customCompounds)
            }
            val doseNotes = decodeArray(payload.optJSONArray("doseNotes")) { decodeDoseNote(it.toString()) }
            val foodSuppressions = decodeArray(payload.optJSONArray("foodSuppressions")) { decodeFoodSuppression(it.toString()) }
            val presets = decodeArray(payload.optJSONArray("presets")) { decodePreset(it.toString()) }
            val inventory = decodeArray(payload.optJSONArray("inventory")) { decodeInventory(it.toString()) }

            ParsedBiohackVault(
                schemaVersion = schemaVersion,
                exportedAtMs = exportedAtMs,
                stack = stack,
                doses = doses,
                protocols = protocols,
                observationCount = obsCount,
                evidenceLedger = evidence,
                metabolicLogs = metabolic,
                sailingSessions = sailing,
                biomarkerPanels = panels,
                schedules = schedules,
                customCompounds = customCompounds,
                compoundOverrides = compoundOverrides,
                doseNotes = doseNotes,
                foodSuppressions = foodSuppressions,
                presets = presets,
                inventory = inventory,
                captures = captures,
                rawDoses = rawDoses.toMap(),
                recoveries = payload.optJSONObject("recoveries")?.let { rows ->
                    rows.keys().asSequence().associateWith { rows.getString(it) }
                }.orEmpty(),
            )
        } catch (e: BiohackBackupException) {
            throw e
        } catch (e: Exception) {
            throw BiohackBackupException("Malformed Biohack vault record payload: ${e.message}", e)
        }
    }

    private inline fun <T> decodeArray(arr: JSONArray?, decode: (JSONObject) -> T): List<T> {
        if (arr == null) return emptyList()
        return buildList(arr.length()) {
            for (i in 0 until arr.length()) {
                add(decode(arr.getJSONObject(i)))
            }
        }
    }

    private fun canonicalizeJsonValue(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> {
            val keys = buildList {
                val it = value.keys()
                while (it.hasNext()) add(it.next())
            }.sorted()
            val sb = StringBuilder("{")
            keys.forEachIndexed { idx, k ->
                if (idx > 0) sb.append(',')
                sb.append(jsonQuote(k)).append(':').append(canonicalizeJsonValue(value.get(k)))
            }
            sb.append('}')
            sb.toString()
        }
        is JSONArray -> {
            val sb = StringBuilder("[")
            for (i in 0 until value.length()) {
                if (i > 0) sb.append(',')
                sb.append(canonicalizeJsonValue(value.get(i)))
            }
            sb.append(']')
            sb.toString()
        }
        is String -> jsonQuote(value)
        is Boolean -> if (value) "true" else "false"
        is Number -> {
            val d = value.toDouble()
            if (value is Int || value is Long || value is Short || value is Byte) {
                value.toString()
            } else if (d.isFinite() && d == d.toLong().toDouble() && !value.toString().contains('E', ignoreCase = true)) {
                // Keep exact numeric representation normalized between 1.0 and 1 across JSON parsers.
                d.toLong().toString()
            } else {
                value.toString()
            }
        }
        else -> jsonQuote(value.toString())
    }

    private fun jsonQuote(s: String): String {
        val sb = StringBuilder(s.length + 2)
        sb.append('"')
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (ch.code < 0x20) sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                    else sb.append(ch)
                }
            }
        }
        sb.append('"')
        return sb.toString()
    }

    private fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }
}

internal fun captureOffsetSeconds(
    epochSec: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Int = zone.rules.getOffset(Instant.ofEpochSecond(epochSec)).totalSeconds

internal fun stampCaptureOffsetIfMissing(
    event: DoseEvent,
    zone: ZoneId = ZoneId.systemDefault(),
): DoseEvent = if (event.utcOffsetSeconds != null) {
    event
} else {
    event.copy(utcOffsetSeconds = captureOffsetSeconds(event.takenAtEpochSec, zone))
}

/**
 * Shared PK persistence validators enforcing strict [UnitFamily], distinct `stepIndex`,
 * finite positive thresholds, and normalized compound-override keys across both
 * [InMemoryBiohackStore] and [SqliteBiohackStore] (and vault JSON import).
 */
internal object BiohackStoreValidation {

    fun normalizeCompoundKey(compoundId: String): String = compoundId.trim().lowercase(Locale.US)

    private fun resolveCompoundSpec(
        compoundId: String,
        customCompounds: List<PkCompoundSpec>,
    ): PkCompoundSpec? {
        val norm = normalizeCompoundKey(compoundId)
        if (norm.isEmpty()) return null
        return customCompounds.firstOrNull { spec ->
            spec.id.equals(norm, ignoreCase = true) ||
                spec.aliases.any { it.equals(norm, ignoreCase = true) }
        } ?: PkCompoundCatalog.findByIdOrAlias(norm)
    }

    fun validateSchedule(
        schedule: DoseSchedule,
        customCompounds: List<PkCompoundSpec> = emptyList(),
    ): DoseSchedule {
        val stepIndices = schedule.steps.map { it.stepIndex }
        require(stepIndices.distinct().size == stepIndices.size) {
            "DoseSchedule '${schedule.id}' contains duplicate stepIndex values: $stepIndices"
        }
        val families = schedule.steps.map { it.doseQuantity.family }.distinct()
        require(families.size == 1) {
            "DoseSchedule '${schedule.id}' mixes incompatible UnitFamilies across steps: $families"
        }
        val targetSpec = resolveCompoundSpec(schedule.compoundId, customCompounds)
        if (targetSpec != null) {
            val stepFamily = families.single()
            require(stepFamily == targetSpec.unitFamily) {
                "DoseSchedule '${schedule.id}' step UnitFamily ($stepFamily) does not match " +
                    "'${targetSpec.id}' unitFamily (${targetSpec.unitFamily})"
            }
        }
        return schedule.copy(steps = schedule.steps.sortedBy { it.stepIndex })
    }

    fun validateCustomCompound(spec: PkCompoundSpec): PkCompoundSpec {
        if (spec.titrationCadence.isNotEmpty()) {
            val cadenceIndices = spec.titrationCadence.map { it.stepIndex }
            require(cadenceIndices.distinct().size == cadenceIndices.size) {
                "Custom compound '${spec.id}' titrationCadence contains duplicate stepIndex values: $cadenceIndices"
            }
            for (step in spec.titrationCadence) {
                require(step.doseQuantity.family == spec.unitFamily) {
                    "Custom compound '${spec.id}' titration step ${step.stepIndex} UnitFamily " +
                        "(${step.doseQuantity.family}) does not match unitFamily (${spec.unitFamily})"
                }
            }
        }
        spec.bedtimeCautionCanonicalMg?.let {
            require(it.isFinite() && it > 0.0) { "bedtimeCautionCanonicalMg must be finite and > 0" }
        }
        spec.bedtimeHighRiskCanonicalMg?.let {
            require(it.isFinite() && it > 0.0) { "bedtimeHighRiskCanonicalMg must be finite and > 0" }
        }
        spec.clearanceThresholdCanonical?.let {
            require(it.isFinite() && it > 0.0) { "clearanceThresholdCanonical must be finite and > 0" }
        }
        return if (spec.titrationCadence.size > 1) {
            spec.copy(titrationCadence = spec.titrationCadence.sortedBy { it.stepIndex })
        } else {
            spec
        }
    }

    fun validateAndNormalizeOverride(
        override: PkCompoundOverride,
        customCompounds: List<PkCompoundSpec> = emptyList(),
    ): PkCompoundOverride {
        val normId = normalizeCompoundKey(override.compoundId)
        require(normId.isNotEmpty()) { "compoundId must not be blank" }
        val targetSpec = resolveCompoundSpec(normId, customCompounds)
        if (targetSpec != null) {
            require(targetSpec.halfLifeHours != null) {
                "Personal half-life override is only valid for first-order kinetic compounds, " +
                    "not '${targetSpec.id}' (${targetSpec.model::class.simpleName})"
            }
        }
        return override.copy(compoundId = normId)
    }

    /**
     * Resolves an updated [DoseEvent] so editing via UI forms that omit v3 provenance fields
     * never strips `FOOD_LOG_*` or `SCHEDULE` provenance / `externalRefId` deduplication keys.
     */
    fun resolveUpdatedDose(existing: DoseEvent?, incoming: DoseEvent): DoseEvent {
        val base = when {
            existing != null && existing.sourceKind.isFoodDerived -> incoming.copy(
                sourceKind = if (incoming.sourceKind.isFoodDerived) incoming.sourceKind else existing.sourceKind,
                externalRefId = incoming.externalRefId ?: existing.externalRefId,
                userModified = true,
            )
            existing != null && existing.sourceKind == DoseSourceKind.SCHEDULE -> {
                val sameCompound = existing.compoundId.equals(incoming.compoundId, ignoreCase = true)
                if (sameCompound && incoming.sourceKind == DoseSourceKind.MANUAL && incoming.externalRefId == null) {
                    incoming.copy(
                        sourceKind = existing.sourceKind,
                        externalRefId = existing.externalRefId,
                        scheduleId = incoming.scheduleId ?: existing.scheduleId,
                        userModified = true,
                    )
                } else if (sameCompound) {
                    incoming.copy(
                        externalRefId = incoming.externalRefId ?: existing.externalRefId,
                        scheduleId = incoming.scheduleId ?: existing.scheduleId,
                        userModified = true,
                    )
                } else {
                    incoming.copy(userModified = true)
                }
            }
            incoming.sourceKind.isFoodDerived -> incoming.copy(userModified = true)
            else -> incoming
        }
        val preservedOffset = if (
            incoming.utcOffsetSeconds == null &&
            existing != null &&
            existing.utcOffsetSeconds != null &&
            existing.takenAtEpochSec == incoming.takenAtEpochSec
        ) {
            existing.utcOffsetSeconds
        } else {
            base.utcOffsetSeconds
        }
        return base.copy(utcOffsetSeconds = preservedOffset, stack = existing?.stack)
    }

    /**
     * Pure deterministic supply-counter decrement for a confirmed [event] against [inventory].
     * Uses unit-aware mass/volume conversion (and active vial concentration when inventory is
     * tracked in `mL`) or discrete `1.0` per confirmed dose for count labels (`doses`, `shots`,
     * `capsules`, `tablets`, etc.).
     */
    fun computeInventoryDecrement(
        event: DoseEvent,
        inventory: PkInventoryItem,
        compoundPresets: List<PkPreset> = emptyList(),
    ): Double {
        val unitKey = inventory.unitLabel.trim().lowercase(Locale.US)
        if (event.doseUnknown) {
            return when (unitKey) {
                "mg", "mcg", "ug", "µg", "g", "gm", "ml", "iu" -> 0.0
                else -> 1.0
            }
        }
        return when (unitKey) {
            "mg" -> if (event.doseUnit.family == UnitFamily.MASS) event.doseMg.coerceAtLeast(0.0) else 1.0
            "mcg", "ug", "µg" -> if (event.doseUnit.family == UnitFamily.MASS) (event.doseMg * 1_000.0).coerceAtLeast(0.0) else 1.0
            "g", "gm" -> if (event.doseUnit.family == UnitFamily.MASS) (event.doseMg / 1_000.0).coerceAtLeast(0.0) else 1.0
            "iu" -> if (event.doseUnit.family == UnitFamily.ACTIVITY) event.doseAmount.coerceAtLeast(0.0) else 1.0
            "ml" -> when {
                event.doseUnit.family == UnitFamily.VOLUME -> event.doseAmount.coerceAtLeast(0.0)
                event.doseUnit.family == UnitFamily.MASS -> {
                    val vialPreset = compoundPresets.firstOrNull {
                        it.mode == PkPresetMode.VIAL_RECONSTITUTION &&
                            (it.vialMg ?: 0.0) > 0.0 &&
                            (it.diluentMl ?: 0.0) > 0.0
                    }
                    if (vialPreset != null) {
                        val conc = vialPreset.vialMg!! / vialPreset.diluentMl!!
                        if (conc.isFinite() && conc > 0.0) (event.doseMg / conc).coerceAtLeast(0.0) else 1.0
                    } else {
                        1.0
                    }
                }
                else -> 1.0
            }
            else -> 1.0
        }
    }
}

/**
 * Pure JVM in-memory [BiohackStore] for unit tests and previews.
 */
class InMemoryBiohackStore : BiohackStore {
    private val lock = Any()
    private val stack = LinkedHashMap<String, StackCompound>()
    private val doses = LinkedHashMap<String, DoseEvent>()
    private val captures = LinkedHashMap<String, DoseCaptureRecord>()
    private val rawRows = LinkedHashMap<String, String>()
    private val doseNotes = LinkedHashMap<String, DoseSessionNote>()
    private val foodSuppressions = LinkedHashMap<String, PkFoodSuppression>()
    private val schedules = LinkedHashMap<String, DoseSchedule>()
    private val customCompounds = LinkedHashMap<String, PkCompoundSpec>()
    private val compoundOverrides = LinkedHashMap<String, PkCompoundOverride>()
    private val presets = LinkedHashMap<String, PkPreset>()
    private val inventory = LinkedHashMap<String, PkInventoryItem>()
    private val trials = LinkedHashMap<String, TrialRecord>()
    private val evidence = LinkedHashMap<String, EvidenceEntry>()
    private val metabolic = LinkedHashMap<String, MetabolicDayLog>()
    private val sailing = LinkedHashMap<String, StoredSailingSession>()
    private val panels = LinkedHashMap<String, BiomarkerPanel>()
    private val twinStates = LinkedHashMap<String, String>()

    private fun captureDoseLocked(event: DoseEvent) {
        val key = BiohackStoreValidation.normalizeCompoundKey(event.compoundId)
        val before = inventory[key]?.takeUnless { event.sourceKind.isFoodDerived }
        val record = DoseCaptureRecord.atCapture(event, before, listPresets(key))
        captures[event.id] = record
        if (before != null && record.applied > 0.0) {
            inventory[key] = before.copy(remainingAmount = before.remainingAmount - record.applied)
        }
    }

    override fun listStack(): List<StackCompound> = synchronized(lock) { stack.values.toList() }
    override fun upsertStackCompound(item: StackCompound) = synchronized(lock) {
        stack[item.id] = item
        BiohackMutationSignal.noteCommitted()
    }
    override fun logDose(event: DoseEvent) = synchronized(lock) {
        val stamped = stampCaptureOffsetIfMissing(event)
        captures[stamped.id]?.let { record -> record.verifyReplay(stamped); return@synchronized }
        doses[stamped.id]?.let { existing ->
            require(existing == stamped) { "A different dose already uses this ID." }
            return@synchronized
        }
        captureDoseLocked(stamped)
        doses[stamped.id] = stamped
        BiohackMutationSignal.noteCommitted()
    }
    override fun originalDose(id: String) = synchronized(lock) { captures[id]?.original }

    override fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>) = synchronized(lock) {
        val stampedEvents = events.map { stampCaptureOffsetIfMissing(it) }
        val fresh = prepareDoseStack(recipe, stampedEvents, captures::get, doses::get) {
            captures.values.mapNotNull { it.original.stack }
        }
        for (dose in fresh) {
            captureDoseLocked(dose)
            doses[dose.id] = dose
        }
        if (fresh.isNotEmpty()) BiohackMutationSignal.noteCommitted()
        fresh.isNotEmpty()
    }

    override fun updateDose(event: DoseEvent) = synchronized(lock) {
        val existing = requireNotNull(doses[event.id]) { "This dose is no longer saved." }
        val effective = stampCaptureOffsetIfMissing(BiohackStoreValidation.resolveUpdatedDose(existing, event))
        rawRows[event.id]?.let { rawRows[event.id] = correctedDosePayload(it, existing, effective) }
        doses[effective.id] = effective
        BiohackMutationSignal.noteCommitted()
    }
    override fun deleteDose(id: String): Boolean = deleteDoseForUndo(id, java.util.UUID.randomUUID().toString())
    override fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean): Boolean = synchronized(lock) {
        val removed = doses[id] ?: return@synchronized false
        val key = BiohackStoreValidation.normalizeCompoundKey(removed.compoundId)
        // A dose logged before the capture ledger has no record: credit what logging it would have debited.
        val capture = captures[id] ?: inventory[key]?.takeUnless { removed.sourceKind.isFoodDerived }?.let { current ->
            val debit = BiohackStoreValidation.computeInventoryDecrement(removed, current, listPresets(removed.compoundId))
                .takeIf { it.isFinite() } ?: 0.0
            DoseCaptureRecord(removed, current.copy(remainingAmount = current.remainingAmount + debit), debit)
        }
        val originalKey = capture?.original?.compoundId?.let(BiohackStoreValidation::normalizeCompoundKey) ?: key
        val credit = if (journalOnly) null else capture?.creditedStock(inventory[originalKey])
        val suppression = removed.externalRefId?.takeIf { removed.sourceKind.isFoodDerived }?.let {
            PkFoodSuppression(it, BiohackStore.SUPPRESSION_REASON_USER_DELETED, System.currentTimeMillis() / 1_000L)
        }
        val retired = (capture ?: DoseCaptureRecord(removed, null, 0.0)).copy(
            retirement = operationId, deletedDose = removed, deletedNotes = getDoseNotes(id),
            journalOnly = journalOnly, deletedRaw = rawRows[id], deletionSuppression = suppression,
            previousSuppression = suppression?.let { foodSuppressions[it.externalRefId] },
        )
        captures[id] = retired
        doses.remove(id)
        rawRows.remove(id)
        if (suppression != null) foodSuppressions[suppression.externalRefId] = suppression else {
            if (credit != null) inventory[originalKey] = credit
        }
        val noteIds = doseNotes.values.filter { it.doseId == id }.map { it.id }
        noteIds.forEach { doseNotes.remove(it) }
        BiohackMutationSignal.noteCommitted()
        true
    }
    override fun restoreDeletedDose(id: String, operationId: String): Boolean = synchronized(lock) {
        val record = captures[id]?.takeIf { it.retirement == operationId } ?: return@synchronized false
        val dose = checkNotNull(record.deletedDose)
        val key = BiohackStoreValidation.normalizeCompoundKey(record.original.compoundId)
        val debit = record.reappliedStock(inventory[key])
        check(id !in doses && dose.externalRefId?.let { findDoseByExternalRef(it) } == null) { "This dose ID is in use." }
        record.deletionSuppression?.let { owned ->
            check(foodSuppressions[owned.externalRefId] == owned) { "This food dose has a newer removal." }
        }
        if (debit != null) inventory[key] = debit
        doses[id] = dose
        record.deletedRaw?.let { rawRows[id] = it }
        record.deletionSuppression?.let { owned ->
            if (foodSuppressions[owned.externalRefId] == owned) {
                if (record.previousSuppression == null) foodSuppressions.remove(owned.externalRefId)
                else foodSuppressions[owned.externalRefId] = record.previousSuppression
            }
        }
        record.deletedNotes.forEach { doseNotes[it.id] = it }
        captures[id] = record.copy(retirement = null, deletedDose = null, deletedNotes = emptyList(), deletedRaw = null, journalOnly = false, previousSuppression = null, deletionSuppression = null)
        BiohackMutationSignal.noteCommitted()
        true
    }
    override fun capturedStock(id: String) = synchronized(lock) { captures[id]?.stockEffect }
    override fun doseRetired(id: String) = synchronized(lock) { captures[id]?.retirement != null }
    private val recoveryRows = mutableMapOf<String, String>()
    override fun saveRecovery(id: String, payload: String) = synchronized(lock) { recoveryRows[id] = payload }
    override fun deleteRecovery(id: String) { synchronized(lock) { recoveryRows.remove(id) } }
    override fun recoveries(): Map<String, String> = synchronized(lock) { recoveryRows.toMap() }

    override fun getDoseById(id: String): DoseEvent? = synchronized(lock) { doses[id] }
    override fun findDoseByExternalRef(externalRefId: String): DoseEvent? = synchronized(lock) {
        if (externalRefId.isBlank()) return@synchronized null
        doses.values.firstOrNull { it.externalRefId == externalRefId }
    }
    override fun upsertFoodDerivedDose(event: DoseEvent): FoodDoseUpsertStatus = synchronized(lock) {
        val ref = event.externalRefId?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Food-derived dose must have non-blank externalRefId")
        require(event.sourceKind.isFoodDerived) {
            "upsertFoodDerivedDose requires FOOD_LOG_* sourceKind, got ${event.sourceKind}"
        }
        if (foodSuppressions.containsKey(ref)) return@synchronized FoodDoseUpsertStatus.SKIPPED_SUPPRESSED
        val existing = doses.values.firstOrNull { it.externalRefId == ref } ?: doses[event.id]
        if (existing != null) {
            if (existing.userModified) return@synchronized FoodDoseUpsertStatus.SKIPPED_USER_MODIFIED
            val updated = event.copy(id = existing.id, externalRefId = ref, userModified = false)
            if (updated != existing) {
                doses[existing.id] = updated
                BiohackMutationSignal.noteCommitted()
            }
            return@synchronized FoodDoseUpsertStatus.UPDATED
        }
        doses[event.id] = event.copy(externalRefId = ref, userModified = false)
        BiohackMutationSignal.noteCommitted()
        FoodDoseUpsertStatus.INSERTED
    }
    override fun suppressExternalRef(externalRefId: String, reason: String, suppressedAtEpochSec: Long) =
        synchronized(lock) {
            val suppression = PkFoodSuppression(externalRefId, reason, suppressedAtEpochSec)
            foodSuppressions[suppression.externalRefId] = suppression
            BiohackMutationSignal.noteCommitted()
        }
    override fun isExternalRefSuppressed(externalRefId: String): Boolean = synchronized(lock) {
        foodSuppressions.containsKey(externalRefId)
    }
    override fun listFoodSuppressions(): List<PkFoodSuppression> = synchronized(lock) {
        foodSuppressions.values.sortedBy { it.externalRefId }
    }
    override fun deleteOrphanFoodDoses(
        dayStartEpochSec: Long,
        dayEndEpochSec: Long,
        activeExternalRefs: Set<String>,
        removedFoodIds: Set<String>?,
    ): Int = synchronized(lock) {
        val orphanIds = doses.values
            .filter { d ->
                d.takenAtEpochSec in dayStartEpochSec..dayEndEpochSec &&
                    d.sourceKind.isFoodDerived &&
                    !d.userModified &&
                    (d.externalRefId == null || d.externalRefId !in activeExternalRefs) &&
                    (removedFoodIds == null || foodSourceId(d.externalRefId) in removedFoodIds) &&
                    PkFoodSyncEngine.UNRESOLVED + d.externalRefId !in recoveryRows
            }
            .map { it.id }
        for (id in orphanIds) {
            doses.remove(id)
            val noteIds = doseNotes.values.filter { it.doseId == id }.map { it.id }
            noteIds.forEach { doseNotes.remove(it) }
        }
        (orphanIds.size).also { if (it > 0) BiohackMutationSignal.noteCommitted() }
    }
    override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean =
        confirmScheduledStack(listOf(ScheduledDoseConfirmation(scheduleId, slotKey, doseEvent))) > 0
    override fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int = synchronized(lock) {
        var inserted = 0
        for (item in items) {
            val alreadyExists = captures[item.doseEvent.id]?.let { !it.isUndoneSlot(item.slotKey) } == true ||
                doses.containsKey(item.doseEvent.id) ||
                doses.values.any { it.externalRefId == item.slotKey }
            if (!alreadyExists) {
                val confirmed = item.doseEvent.copy(
                    scheduleId = item.scheduleId,
                    sourceKind = DoseSourceKind.SCHEDULE,
                    externalRefId = item.slotKey,
                )
                doses[confirmed.id] = confirmed
                captureDoseLocked(confirmed)
                inserted++
            }
        }
        (inserted).also { if (it > 0) BiohackMutationSignal.noteCommitted() }
    }
    override fun insertDoseNote(note: DoseSessionNote) = synchronized(lock) {
        require(doses.containsKey(note.doseId)) { "Cannot insert note for unknown doseId '${note.doseId}'" }
        doseNotes[note.id] = note
        BiohackMutationSignal.noteCommitted()
    }
    override fun getDoseNotes(doseId: String): List<DoseSessionNote> = synchronized(lock) {
        doseNotes.values
            .filter { it.doseId == doseId }
            .sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
    }
    override fun listAllDoseNotes(): List<DoseSessionNote> = synchronized(lock) {
        doseNotes.values.sortedWith(compareBy<DoseSessionNote> { it.recordedAtEpochSec }.thenBy { it.id })
    }
    override fun deleteDoseNote(noteId: String): Boolean = synchronized(lock) {
        (doseNotes.remove(noteId) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    override fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent> = synchronized(lock) {
        doses.values
            .filter { it.takenAtEpochSec in startEpochSec..endEpochSec }
            .sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
    }
    override fun listAllDoses(): List<DoseEvent> = synchronized(lock) {
        doses.values.sortedWith(compareBy<DoseEvent> { it.takenAtEpochSec }.thenBy { it.id })
    }
    override fun doseExportPayloads(): List<String> = synchronized(lock) {
        listAllDoses().map { rawRows[it.id] ?: BiohackJsonCodec.encodeDose(it) }
    }
    override fun recentDoses(limit: Int): List<DoseEvent> = synchronized(lock) {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return@synchronized emptyList()
        doses.values
            .sortedWith(compareByDescending<DoseEvent> { it.takenAtEpochSec }.thenByDescending { it.id })
            .take(safeLimit)
    }
    override fun listSchedules(): List<DoseSchedule> = synchronized(lock) {
        schedules.values.sortedBy { it.id }
    }
    override fun upsertSchedule(schedule: DoseSchedule) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateSchedule(schedule, customCompounds.values.toList())
        schedules[validated.id] = validated
        BiohackMutationSignal.noteCommitted()
    }
    override fun deleteSchedule(id: String): Boolean = synchronized(lock) {
        (schedules.remove(id) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    override fun listCustomCompounds(): List<PkCompoundSpec> = synchronized(lock) {
        customCompounds.values.sortedBy { it.id }
    }
    override fun upsertCustomCompound(spec: PkCompoundSpec) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateCustomCompound(spec)
        customCompounds[validated.id] = validated
        BiohackMutationSignal.noteCommitted()
    }
    override fun deleteCustomCompound(id: String): Boolean = synchronized(lock) {
        (customCompounds.remove(id) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    override fun listCompoundOverrides(): List<PkCompoundOverride> = synchronized(lock) {
        compoundOverrides.values.sortedBy { it.compoundId }
    }
    override fun getCompoundOverride(compoundId: String): PkCompoundOverride? = synchronized(lock) {
        compoundOverrides[BiohackStoreValidation.normalizeCompoundKey(compoundId)]
    }
    override fun upsertCompoundOverride(override: PkCompoundOverride) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateAndNormalizeOverride(override, customCompounds.values.toList())
        compoundOverrides[validated.compoundId] = validated
        BiohackMutationSignal.noteCommitted()
    }
    override fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) {
        synchronized(lock) {
            if (getCompoundOverride(id) == applied && applied != previous) {
                if (previous == null) deleteCompoundOverride(id) else upsertCompoundOverride(previous)
            }
        }
    }
    override fun deleteCompoundOverride(compoundId: String): Boolean = synchronized(lock) {
        (compoundOverrides.remove(BiohackStoreValidation.normalizeCompoundKey(compoundId)) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    override fun listPresets(compoundId: String?): List<PkPreset> = synchronized(lock) {
        val filterKey = compoundId?.takeIf { it.isNotBlank() }?.let(BiohackStoreValidation::normalizeCompoundKey)
        presets.values
            .filter { filterKey == null || BiohackStoreValidation.normalizeCompoundKey(it.compoundId) == filterKey }
            .sortedWith(compareBy<PkPreset> { it.compoundId }.thenBy { it.createdAtEpochSec }.thenBy { it.id })
    }
    override fun upsertPreset(preset: PkPreset) = synchronized(lock) {
        val normalized = preset.copy(compoundId = BiohackStoreValidation.normalizeCompoundKey(preset.compoundId))
        presets[normalized.id] = normalized
        BiohackMutationSignal.noteCommitted()
    }
    override fun deletePreset(id: String): Boolean = synchronized(lock) {
        (presets.remove(id) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    override fun listInventory(): List<PkInventoryItem> = synchronized(lock) {
        inventory.values.sortedBy { it.compoundId }
    }
    override fun getInventory(compoundId: String): PkInventoryItem? = synchronized(lock) {
        inventory[BiohackStoreValidation.normalizeCompoundKey(compoundId)]
    }
    override fun upsertInventory(item: PkInventoryItem) = synchronized(lock) {
        val key = BiohackStoreValidation.normalizeCompoundKey(item.compoundId)
        if (inventory[key] != item) invalidateStock(key)
        inventory[key] = item.copy(compoundId = key)
        BiohackMutationSignal.noteCommitted()
    }
    override fun deleteInventory(compoundId: String): Boolean = synchronized(lock) {
        val key = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        invalidateStock(key)
        (inventory.remove(key) != null).also { if (it) BiohackMutationSignal.noteCommitted() }
    }
    private fun invalidateStock(key: String) {
        captures.replaceAll { _, record ->
            if (record.stockBefore?.compoundId == key) record.copy(counterReplaced = true) else record
        }
    }

    override fun listTrials(): List<TrialRecord> = synchronized(lock) {
        trials.values.sortedByDescending { it.protocol.frozenAtEpochSec }
    }
    override fun activeTrial(): TrialRecord? = synchronized(lock) {
        trials.values.firstOrNull { it.state.isActiveTrial }
    }
    override fun saveTrial(trial: TrialRecord) {
        synchronized(lock) {
            trials[trial.protocol.trialId] = trial
            trial.evidence?.let { evidence[it.evidenceId] = it }
            BiohackMutationSignal.noteCommitted()
        }
    }
    override fun listEvidence(): List<EvidenceEntry> = synchronized(lock) {
        evidence.values.sortedByDescending { it.auditedAtEpochSec }
    }
    override fun saveEvidence(entry: EvidenceEntry) = synchronized(lock) {
        evidence[entry.evidenceId] = entry
        BiohackMutationSignal.noteCommitted()
    }
    override fun metabolicLog(date: String): MetabolicDayLog? = synchronized(lock) { metabolic[date] }
    override fun listMetabolicLogs(): List<MetabolicDayLog> = synchronized(lock) {
        metabolic.values.sortedBy { it.date }
    }
    override fun saveMetabolicLog(log: MetabolicDayLog) = synchronized(lock) {
        metabolic[log.date] = log
        BiohackMutationSignal.noteCommitted()
    }
    override fun listSailingSessions(): List<StoredSailingSession> = synchronized(lock) {
        sailing.values.sortedByDescending { it.report.startedAtSec }
    }
    override fun saveSailingSession(session: StoredSailingSession) = synchronized(lock) {
        sailing[session.report.sessionId] = session
        BiohackMutationSignal.noteCommitted()
    }
    override fun listBiomarkerPanels(): List<BiomarkerPanel> = synchronized(lock) {
        panels.values.sortedBy { it.date }
    }
    override fun saveBiomarkerPanel(panel: BiomarkerPanel) = synchronized(lock) {
        panels[panel.panelId] = panel
        BiohackMutationSignal.noteCommitted()
    }

    override fun exportBackupJson(nowMs: Long): String = synchronized(lock) {
        BiohackJsonCodec.exportVaultJson(
            nowMs = nowMs,
            stack = stack.values.toList(),
            doses = doses.values.toList(),
            protocols = trials.values.toList(),
            evidenceLedger = evidence.values.toList(),
            metabolicLogs = metabolic.values.toList(),
            sailingSessions = sailing.values.toList(),
            biomarkerPanels = panels.values.toList(),
            schedules = schedules.values.toList(),
            customCompounds = customCompounds.values.toList(),
            compoundOverrides = compoundOverrides.values.toList(),
            doseNotes = doseNotes.values.toList(),
            foodSuppressions = foodSuppressions.values.toList(),
            presets = presets.values.toList(),
            inventory = inventory.values.toList(),
            recoveries = recoveryRows,
            capturePayloads = captures.values.sortedBy { it.original.id }.map { it.json() },
            rawDoses = rawRows,
        )
    }

    override fun importBackupJson(json: String): BiohackRestoreSummary {
        // Parse & verify SHA-256 strictly BEFORE acquiring lock or mutating any row.
        val parsed = BiohackJsonCodec.parseAndVerifyVaultJson(json)
        synchronized(lock) {
            // The vault file wins: its doses, notes, supply and capture records replace what is on the phone.
            val kept = parsed.captures.mapTo(HashSet()) { it.original.id }
            parsed.doses.forEach { d -> if (d.id !in kept) captures.remove(d.id) }
            // A dose the file says was removed is removed here too, with its notes.
            parsed.captures.filter { it.retirement != null }.forEach { r ->
                doses.remove(r.original.id); rawRows.remove(r.original.id); doseNotes.values.removeAll { it.doseId == r.original.id }
            }
            // Supply is the file's number: doses newer than the file must not give back more than they took.
            parsed.inventory.forEach { invalidateStock(BiohackStoreValidation.normalizeCompoundKey(it.compoundId)) }
            parsed.captures.forEach { captures[it.original.id] = it }
            rawRows.putAll(parsed.rawDoses)
            parsed.stack.forEach { stack[it.id] = it }
            parsed.doses.forEach { d ->
                PkFoodSyncEngine.protectImportedSource(this, d)
                doses[d.id] = d
            }
            parsed.doseNotes.forEach { note ->
                if (doses.containsKey(note.doseId)) {
                    doseNotes[note.id] = note
                }
            }
            parsed.foodSuppressions.forEach { foodSuppressions[it.externalRefId] = it }
            parsed.customCompounds.forEach { customCompounds[it.id] = it }
            parsed.schedules.forEach { schedules[it.id] = it }
            parsed.compoundOverrides.forEach { compoundOverrides[it.compoundId] = it }
            parsed.presets.forEach { p ->
                val norm = p.copy(compoundId = BiohackStoreValidation.normalizeCompoundKey(p.compoundId))
                presets[norm.id] = norm
            }
            parsed.inventory.forEach { inv ->
                val key = BiohackStoreValidation.normalizeCompoundKey(inv.compoundId)
                inventory[key] = inv.copy(compoundId = key)
            }
            parsed.protocols.forEach { t ->
                trials[t.protocol.trialId] = t
                t.evidence?.let { evidence[it.evidenceId] = it }
            }
            parsed.evidenceLedger.forEach { evidence[it.evidenceId] = it }
            parsed.metabolicLogs.forEach { metabolic[it.date] = it }
            parsed.sailingSessions.forEach { sailing[it.report.sessionId] = it }
            parsed.biomarkerPanels.forEach { panels[it.panelId] = it }
            BiohackMutationSignal.noteCommitted()
        }
        return BiohackRestoreSummary(
            schemaVersion = parsed.schemaVersion,
            exportedAtMs = parsed.exportedAtMs,
            stackCount = parsed.stack.size,
            doseCount = parsed.doses.size,
            protocolCount = parsed.protocols.size,
            observationCount = parsed.observationCount,
            evidenceCount = parsed.evidenceLedger.size,
            metabolicCount = parsed.metabolicLogs.size,
            sailingCount = parsed.sailingSessions.size,
            biomarkerPanelCount = parsed.biomarkerPanels.size,
            scheduleCount = parsed.schedules.size,
            customCompoundCount = parsed.customCompounds.size,
            compoundOverrideCount = parsed.compoundOverrides.size,
            doseNoteCount = parsed.doseNotes.size,
            foodSuppressionCount = parsed.foodSuppressions.size,
            presetCount = parsed.presets.size,
            inventoryCount = parsed.inventory.size,
        )
    }

    override fun runMaintenance(): DbMaintenanceResult = DbMaintenanceResult(
        dbName = "in_memory_biohack_store",
        quickCheckOk = true,
        quickCheckMessage = "ok",
        walCheckpointed = true,
        optimized = true,
        sizeBytes = 0L,
    )

    override fun readTwinStateJson(key: String): String? = synchronized(lock) { twinStates[key] }

    override fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int,
        key: String,
    ) {
        synchronized(lock) {
            twinStates[key] = payloadJson
        }
    }

    override fun clearAll() = synchronized(lock) {
        captures.clear()
        recoveryRows.clear()
        rawRows.clear()
        stack.clear()
        doseNotes.clear()
        doses.clear()
        foodSuppressions.clear()
        schedules.clear()
        customCompounds.clear()
        compoundOverrides.clear()
        presets.clear()
        inventory.clear()
        trials.clear()
        evidence.clear()
        metabolic.clear()
        sailing.clear()
        panels.clear()
        twinStates.clear()
        BiohackMutationSignal.noteCommitted()
    }
}

/**
 * Local app-private SQLite implementation of [BiohackStore] (100% offline, zero network,
 * separate from `noop-core.sqlite` so shared donor schemas remain untouched).
 */
class SqliteBiohackStore(
    context: Context,
    private val dbName: String = DEFAULT_DB_NAME,
) : BiohackStore, AutoCloseable {

    internal val ownerContext = context.applicationContext
    private val dbFile = ownerContext.getDatabasePath(dbName)
    private val helper = OpenHelper(ownerContext, dbName)
    private val lock = Any()

    /** Test-only toggle simulating Android API 26–29 (SQLite < 3.27 without `VACUUM INTO`). */
    @Volatile
    internal var forceLegacySnapshotFallback: Boolean = false

    override fun listStack(): List<StackCompound> = synchronized(lock) {
        queryPayloads(TABLE_STACK, "id ASC").map(BiohackJsonCodec::decodeStack)
    }

    override fun upsertStackCompound(item: StackCompound) = synchronized(lock) {
        upsertPayload(TABLE_STACK, item.id, BiohackJsonCodec.encodeStack(item))
        BiohackMutationSignal.noteCommitted()
    }

    private fun doseContentValues(event: DoseEvent): ContentValues = ContentValues().apply {
        put("id", event.id)
        put("takenAt", event.takenAtEpochSec)
        put("payload", BiohackJsonCodec.encodeDose(event))
        put("dose_amount", event.doseAmount)
        put("dose_unit", event.doseUnit.name)
        put("route", event.route.name)
        put("formulation", event.formulation.name)
        put("fed_state", event.fedState.name)
        if (event.scheduleId != null) put("schedule_id", event.scheduleId) else putNull("schedule_id")
        put("dose_unknown", if (event.doseUnknown) 1 else 0)
        put("note", event.note)
        if (event.overrideHalfLifeHours != null) {
            put("override_half_life_hours", event.overrideHalfLifeHours)
        } else {
            putNull("override_half_life_hours")
        }
        put("source_kind", event.sourceKind.name)
        if (event.externalRefId != null) put("external_ref_id", event.externalRefId) else putNull("external_ref_id")
        put("user_modified", if (event.userModified) 1 else 0)
    }

    private fun upsertDosePreservingNotesLocked(db: SQLiteDatabase, event: DoseEvent) {
        val values = doseContentValues(event)
        // Update in-place first so existing pk_dose_notes FK rows are never wiped by ON DELETE CASCADE.
        val updated = db.update(TABLE_DOSES, values, "id = ?", arrayOf(event.id))
        if (updated == 0) {
            db.insertWithOnConflict(TABLE_DOSES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    private fun getDoseByIdLocked(db: SQLiteDatabase, id: String): DoseEvent? =
        db.rawQuery("SELECT payload FROM $TABLE_DOSES WHERE id = ? LIMIT 1", arrayOf(id)).use { c ->
            if (c.moveToFirst()) BiohackJsonCodec.decodeDose(c.getString(0)) else null
        }

    private fun findDoseByExternalRefLocked(db: SQLiteDatabase, externalRefId: String): DoseEvent? {
        if (externalRefId.isBlank()) return null
        return db.rawQuery(
            "SELECT payload FROM $TABLE_DOSES WHERE external_ref_id = ? LIMIT 1",
            arrayOf(externalRefId),
        ).use { c ->
            if (c.moveToFirst()) BiohackJsonCodec.decodeDose(c.getString(0)) else null
        }
    }

    private fun isExternalRefSuppressedLocked(db: SQLiteDatabase, externalRefId: String): Boolean =
        db.rawQuery(
            "SELECT 1 FROM $TABLE_PK_FOOD_SUPPRESSIONS WHERE external_ref_id = ? LIMIT 1",
            arrayOf(externalRefId),
        ).use { c -> c.moveToFirst() }

    private fun suppressExternalRefLocked(
        db: SQLiteDatabase,
        externalRefId: String,
        reason: String,
        suppressedAtEpochSec: Long,
    ) {
        val validated = PkFoodSuppression(externalRefId, reason, suppressedAtEpochSec)
        val values = ContentValues().apply {
            put("external_ref_id", validated.externalRefId)
            put("reason", validated.reason)
            put("suppressed_at", validated.suppressedAtEpochSec)
        }
        db.insertWithOnConflict(TABLE_PK_FOOD_SUPPRESSIONS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun logDose(event: DoseEvent) = synchronized(lock) {
        val stamped = stampCaptureOffsetIfMissing(event)
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val record = DoseCaptureLedger.get(db, stamped.id)
            if (record != null) {
                record.verifyReplay(stamped)
                return@synchronized
            }
            getDoseByIdLocked(db, stamped.id)?.let { existing ->
                require(existing == stamped) { "A different dose already uses this ID." }
                return@synchronized
            }
            db.insertOrThrow(TABLE_DOSES, null, doseContentValues(stamped))
            captureDoseLocked(db, stamped)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun originalDose(id: String) = synchronized(lock) { DoseCaptureLedger.get(helper.readableDatabase, id)?.original }

    override fun logDoseStack(recipe: StackRecipe, events: List<DoseEvent>) = synchronized(lock) {
        val stampedEvents = events.map { stampCaptureOffsetIfMissing(it) }
        val db = helper.writableDatabase
        db.beginTransaction()
        val inserted = try {
            val fresh = prepareDoseStack(recipe, stampedEvents, { DoseCaptureLedger.get(db, it) }, { getDoseByIdLocked(db, it) }) {
                db.rawQuery("""SELECT payload FROM pk_dose_captures WHERE instr(payload, '"doseStack":') > 0""", null).use { rows ->
                    buildList { while (rows.moveToNext()) DoseCaptureRecord.decode(JSONObject(rows.getString(0))).original.stack?.let(::add) }
                }
            }
            for (dose in fresh) {
                db.insertOrThrow(TABLE_DOSES, null, doseContentValues(dose))
                captureDoseLocked(db, dose)
            }
            db.setTransactionSuccessful()
            fresh.isNotEmpty()
        } finally {
            db.endTransaction()
        }
        if (inserted) BiohackMutationSignal.noteCommitted()
        inserted
    }

    override fun updateDose(event: DoseEvent) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val existing = requireNotNull(getDoseByIdLocked(db, event.id)) { "This dose is no longer saved." }
            val effective = stampCaptureOffsetIfMissing(BiohackStoreValidation.resolveUpdatedDose(existing, event))
            val original = db.rawQuery("SELECT payload FROM $TABLE_DOSES WHERE id = ?", arrayOf(event.id)).use {
                check(it.moveToFirst())
                it.getString(0)
            }
            val values = doseContentValues(effective).apply { put("payload", correctedDosePayload(original, existing, effective)) }
            check(db.update(TABLE_DOSES, values, "id = ?", arrayOf(event.id)) == 1)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun deleteDose(id: String): Boolean = deleteDoseForUndo(id, java.util.UUID.randomUUID().toString())
    override fun deleteDoseForUndo(id: String, operationId: String, journalOnly: Boolean): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        val changed = try {
            val existing = getDoseByIdLocked(db, id) ?: return@synchronized false
            // A dose logged before the capture ledger has no record: credit what logging it would have debited.
            val stored = DoseCaptureLedger.get(db, id)
            val current = getInventoryLocked(db, stored?.original?.compoundId ?: existing.compoundId)
            val legacy = if (stored == null && !existing.sourceKind.isFoodDerived && current != null) {
                val debit = BiohackStoreValidation.computeInventoryDecrement(existing, current, listPresetsLocked(db, existing.compoundId))
                    .takeIf { it.isFinite() } ?: 0.0
                DoseCaptureRecord(existing, current.copy(remainingAmount = current.remainingAmount + debit), debit)
            } else null
            val record = stored ?: legacy
            if (!journalOnly) record?.creditedStock(current)?.let { upsertInventoryLocked(db, it) }
            val suppression = existing.externalRefId?.takeIf { existing.sourceKind.isFoodDerived }?.let {
                PkFoodSuppression(it, BiohackStore.SUPPRESSION_REASON_USER_DELETED, System.currentTimeMillis() / 1_000L)
            }
            val originalPayload = db.rawQuery("SELECT payload FROM $TABLE_DOSES WHERE id = ?", arrayOf(id)).use {
                it.moveToFirst()
                it.getString(0)
            }
            DoseCaptureLedger.put(db, (record ?: DoseCaptureRecord(existing, null, 0.0)).copy(
                retirement = operationId, deletedDose = existing, deletedNotes = getDoseNotes(id), deletedRaw = originalPayload,
                journalOnly = journalOnly, deletionSuppression = suppression,
                previousSuppression = suppression?.let { owned -> listFoodSuppressions().find { it.externalRefId == owned.externalRefId } },
            ))
            if (suppression != null) suppressExternalRefLocked(db, suppression.externalRefId, suppression.reason, suppression.suppressedAtEpochSec)
            db.delete(TABLE_PK_DOSE_NOTES, "dose_id = ?", arrayOf(id))
            val removed = db.delete(TABLE_DOSES, "id = ?", arrayOf(id)) > 0
            db.setTransactionSuccessful()
            removed
        } finally {
            db.endTransaction()
        }
        changed.also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    override fun restoreDeletedDose(id: String, operationId: String): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val record = DoseCaptureLedger.get(db, id)?.takeIf { it.retirement == operationId } ?: return@synchronized false
            val dose = checkNotNull(record.deletedDose)
            val debit = record.reappliedStock(getInventoryLocked(db, record.original.compoundId))
            record.deletionSuppression?.let { owned ->
                check(listFoodSuppressions().find { it.externalRefId == owned.externalRefId } == owned) {
                    "This food dose has a newer removal."
                }
            }
            db.insertOrThrow(TABLE_DOSES, null, doseContentValues(dose).apply { record.deletedRaw?.let { put("payload", it) } })
            if (debit != null) upsertInventoryLocked(db, debit)
            record.deletionSuppression?.let { owned ->
                val removed = db.delete(TABLE_PK_FOOD_SUPPRESSIONS, "external_ref_id = ? AND reason = ? AND suppressed_at = ?",
                    arrayOf(owned.externalRefId, owned.reason, owned.suppressedAtEpochSec.toString()))
                if (removed > 0) record.previousSuppression?.let { before ->
                    suppressExternalRefLocked(db, before.externalRefId, before.reason, before.suppressedAtEpochSec)
                }
            }
            record.deletedNotes.forEach { db.insertOrThrow(TABLE_PK_DOSE_NOTES, null, doseNoteContentValues(it)) }
            DoseCaptureLedger.put(db, record.copy(retirement = null, deletedDose = null, deletedNotes = emptyList(), deletedRaw = null, journalOnly = false, previousSuppression = null, deletionSuppression = null))
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
        true
    }
    override fun capturedStock(id: String) = synchronized(lock) {
        DoseCaptureLedger.get(helper.readableDatabase, id)?.stockEffect
    }
    override fun doseRetired(id: String) = synchronized(lock) { DoseCaptureLedger.get(helper.readableDatabase, id)?.retirement != null }
    override fun saveRecovery(id: String, payload: String) {
        synchronized(lock) {
            helper.writableDatabase.replaceOrThrow("pk_intake_recovery", null, ContentValues().apply {
                put("id", id)
                put("payload", payload)
            })
        }
    }
    override fun deleteRecovery(id: String) { synchronized(lock) { helper.writableDatabase.delete("pk_intake_recovery", "id = ?", arrayOf(id)) } }
    override fun recoveries(): Map<String, String> = synchronized(lock) {
        helper.readableDatabase.rawQuery("SELECT id, payload FROM pk_intake_recovery ORDER BY id", null).use { c ->
            buildMap { while (c.moveToNext()) put(c.getString(0), c.getString(1)) }
        }
    }

    override fun getDoseById(id: String): DoseEvent? = synchronized(lock) {
        getDoseByIdLocked(helper.readableDatabase, id)
    }

    override fun findDoseByExternalRef(externalRefId: String): DoseEvent? = synchronized(lock) {
        findDoseByExternalRefLocked(helper.readableDatabase, externalRefId)
    }

    override fun upsertFoodDerivedDose(event: DoseEvent): FoodDoseUpsertStatus = synchronized(lock) {
        val ref = event.externalRefId?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Food-derived dose must have non-blank externalRefId")
        require(event.sourceKind.isFoodDerived) {
            "upsertFoodDerivedDose requires FOOD_LOG_* sourceKind, got ${event.sourceKind}"
        }
        val db = helper.writableDatabase
        db.beginTransaction()
        var changed = false
        val result = try {
            if (isExternalRefSuppressedLocked(db, ref)) {
                db.setTransactionSuccessful()
                return@synchronized FoodDoseUpsertStatus.SKIPPED_SUPPRESSED
            }
            val existing = findDoseByExternalRefLocked(db, ref) ?: getDoseByIdLocked(db, event.id)
            val status = if (existing != null) {
                if (existing.userModified) {
                    FoodDoseUpsertStatus.SKIPPED_USER_MODIFIED
                } else {
                    val updatedEvent = event.copy(id = existing.id, externalRefId = ref, userModified = false)
                    if (updatedEvent != existing) {
                        changed = db.update(TABLE_DOSES, doseContentValues(updatedEvent), "id = ?", arrayOf(existing.id)) > 0
                    }
                    FoodDoseUpsertStatus.UPDATED
                }
            } else {
                val insertedEvent = event.copy(externalRefId = ref, userModified = false)
                changed = db.insertWithOnConflict(
                    TABLE_DOSES, null, doseContentValues(insertedEvent), SQLiteDatabase.CONFLICT_IGNORE,
                ) != -1L
                FoodDoseUpsertStatus.INSERTED
            }
            db.setTransactionSuccessful()
            status
        } finally {
            db.endTransaction()
        }
        if (changed) BiohackMutationSignal.noteCommitted()
        result
    }

    override fun suppressExternalRef(externalRefId: String, reason: String, suppressedAtEpochSec: Long) =
        synchronized(lock) {
            suppressExternalRefLocked(helper.writableDatabase, externalRefId, reason, suppressedAtEpochSec)
            BiohackMutationSignal.noteCommitted()
        }

    override fun isExternalRefSuppressed(externalRefId: String): Boolean = synchronized(lock) {
        isExternalRefSuppressedLocked(helper.readableDatabase, externalRefId)
    }

    override fun listFoodSuppressions(): List<PkFoodSuppression> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<PkFoodSuppression>()
        db.rawQuery(
            "SELECT external_ref_id, reason, suppressed_at FROM $TABLE_PK_FOOD_SUPPRESSIONS ORDER BY external_ref_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PkFoodSuppression(
                        externalRefId = c.getString(0),
                        reason = c.getString(1),
                        suppressedAtEpochSec = c.getLong(2),
                    ),
                )
            }
        }
        out
    }

    override fun deleteOrphanFoodDoses(
        dayStartEpochSec: Long,
        dayEndEpochSec: Long,
        activeExternalRefs: Set<String>,
        removedFoodIds: Set<String>?,
    ): Int = synchronized(lock) {
        val readDb = helper.readableDatabase
        val orphanIds = mutableListOf<Pair<String, String?>>()
        readDb.rawQuery(
            "SELECT id, external_ref_id FROM $TABLE_DOSES " +
                "WHERE takenAt >= ? AND takenAt <= ? AND source_kind LIKE 'FOOD_LOG_%' AND user_modified = 0",
            arrayOf(dayStartEpochSec.toString(), dayEndEpochSec.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val rowId = c.getString(0)
                val extRef = if (c.isNull(1)) null else c.getString(1)
                if ((extRef == null || extRef !in activeExternalRefs) &&
                    (removedFoodIds == null || foodSourceId(extRef) in removedFoodIds)) {
                    orphanIds.add(rowId to extRef)
                }
            }
        }
        if (orphanIds.isEmpty()) return@synchronized 0
        val db = helper.writableDatabase
        db.beginTransaction()
        val changed = try {
            var deleted = 0
            for ((rowId, ref) in orphanIds) {
                // A vault import, edit or move can finish after the read and before this transaction.
                val count = db.delete(TABLE_DOSES, "id = ? AND user_modified = 0 AND source_kind LIKE 'FOOD_LOG_%' " +
                    "AND takenAt BETWEEN ? AND ? AND COALESCE(external_ref_id, '') = ? " +
                    "AND NOT EXISTS (SELECT 1 FROM pk_intake_recovery WHERE id = ?)",
                    arrayOf(rowId, dayStartEpochSec.toString(), dayEndEpochSec.toString(), ref.orEmpty(),
                        PkFoodSyncEngine.UNRESOLVED + ref))
                if (count > 0) db.delete(TABLE_PK_DOSE_NOTES, "dose_id = ?", arrayOf(rowId))
                deleted += count
            }
            db.setTransactionSuccessful()
            deleted
        } finally {
            db.endTransaction()
        }
        changed.also { if (it > 0) BiohackMutationSignal.noteCommitted() }
    }

    override fun confirmScheduledDose(scheduleId: String, slotKey: String, doseEvent: DoseEvent): Boolean =
        confirmScheduledStack(listOf(ScheduledDoseConfirmation(scheduleId, slotKey, doseEvent))) > 0

    override fun confirmScheduledStack(items: List<ScheduledDoseConfirmation>): Int = synchronized(lock) {
        if (items.isEmpty()) return@synchronized 0
        val db = helper.writableDatabase
        db.beginTransaction()
        val changed = try {
            var inserted = 0
            for (item in items) {
                val normalized = item.doseEvent.copy(
                    scheduleId = item.scheduleId,
                    sourceKind = DoseSourceKind.SCHEDULE,
                    externalRefId = item.slotKey,
                )
                if (DoseCaptureLedger.get(db, normalized.id)?.let { !it.isUndoneSlot(item.slotKey) } == true) continue
                val rowId = db.insertWithOnConflict(
                    TABLE_DOSES,
                    null,
                    doseContentValues(normalized),
                    SQLiteDatabase.CONFLICT_IGNORE,
                )
                if (rowId != -1L) {
                    captureDoseLocked(db, normalized)
                    inserted++
                }
            }
            db.setTransactionSuccessful()
            inserted
        } finally {
            db.endTransaction()
        }
        changed.also { if (it > 0) BiohackMutationSignal.noteCommitted() }
    }

    private fun doseNoteContentValues(note: DoseSessionNote): ContentValues = ContentValues().apply {
        put("id", note.id)
        put("dose_id", note.doseId)
        put("recorded_at", note.recordedAtEpochSec)
        val mood = note.mood
        if (mood != null) put("mood", mood.name) else putNull("mood")
        val intensity = note.intensity
        if (intensity != null) put("intensity", intensity) else putNull("intensity")
        put("tags_json", JSONArray(note.tags).toString())
        put("text", note.text)
    }

    private fun readDoseNoteRow(c: android.database.Cursor): DoseSessionNote {
        val mood = if (c.isNull(3)) null else DoseNoteMood.fromCodeOrNull(c.getString(3))
        val intensity = if (c.isNull(4)) null else c.getInt(4).takeIf { it in 1..5 }
        val tagsJson = c.getString(5) ?: "[]"
        val tags = try {
            val arr = JSONArray(tagsJson)
            buildList(arr.length()) {
                for (i in 0 until arr.length()) {
                    val v = arr.optString(i, "").trim()
                    if (v.isNotEmpty()) add(v)
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
        return DoseSessionNote(
            id = c.getString(0),
            doseId = c.getString(1),
            recordedAtEpochSec = c.getLong(2),
            mood = mood,
            intensity = intensity,
            tags = tags,
            text = c.getString(6) ?: "",
        )
    }

    override fun insertDoseNote(note: DoseSessionNote) = synchronized(lock) {
        val db = helper.writableDatabase
        db.insertWithOnConflict(
            TABLE_PK_DOSE_NOTES,
            null,
            doseNoteContentValues(note),
            SQLiteDatabase.CONFLICT_REPLACE,
        )
        BiohackMutationSignal.noteCommitted()
    }

    override fun getDoseNotes(doseId: String): List<DoseSessionNote> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<DoseSessionNote>()
        db.rawQuery(
            "SELECT id, dose_id, recorded_at, mood, intensity, tags_json, text " +
                "FROM $TABLE_PK_DOSE_NOTES WHERE dose_id = ? ORDER BY recorded_at ASC, id ASC",
            arrayOf(doseId),
        ).use { c ->
            while (c.moveToNext()) out.add(readDoseNoteRow(c))
        }
        out
    }

    override fun listAllDoseNotes(): List<DoseSessionNote> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<DoseSessionNote>()
        db.rawQuery(
            "SELECT id, dose_id, recorded_at, mood, intensity, tags_json, text " +
                "FROM $TABLE_PK_DOSE_NOTES ORDER BY recorded_at ASC, id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) out.add(readDoseNoteRow(c))
        }
        out
    }

    override fun deleteDoseNote(noteId: String): Boolean = synchronized(lock) {
        (helper.writableDatabase.delete(TABLE_PK_DOSE_NOTES, "id = ?", arrayOf(noteId)) > 0).also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    override fun dosesForWindow(startEpochSec: Long, endEpochSec: Long): List<DoseEvent> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<DoseEvent>()
        db.rawQuery(
            "SELECT payload FROM $TABLE_DOSES WHERE takenAt >= ? AND takenAt <= ? ORDER BY takenAt ASC, id ASC",
            arrayOf(startEpochSec.toString(), endEpochSec.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(BiohackJsonCodec.decodeDose(c.getString(0)))
        }
        out
    }

    override fun listAllDoses(): List<DoseEvent> = synchronized(lock) {
        queryPayloads(TABLE_DOSES, "takenAt ASC, id ASC").map(BiohackJsonCodec::decodeDose)
    }

    override fun dosesWithExternalRefPrefix(prefix: String): List<DoseEvent> = synchronized(lock) {
        require(prefix.isNotEmpty())
        // [prefix, prefix with its last char + 1) on idx_doses_external_ref: every ref that starts with prefix.
        val upper = prefix.dropLast(1) + (prefix.last() + 1)
        val out = mutableListOf<DoseEvent>()
        helper.readableDatabase.rawQuery(
            "SELECT payload FROM $TABLE_DOSES WHERE external_ref_id >= ? AND external_ref_id < ? ORDER BY takenAt ASC, id ASC",
            arrayOf(prefix, upper),
        ).use { c ->
            while (c.moveToNext()) out.add(BiohackJsonCodec.decodeDose(c.getString(0)))
        }
        out
    }
    override fun doseExportPayloads(): List<String> = synchronized(lock) {
        queryPayloads(TABLE_DOSES, "takenAt ASC, id ASC")
    }

    override fun recentDoses(limit: Int): List<DoseEvent> = synchronized(lock) {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0) return@synchronized emptyList()
        val db = helper.readableDatabase
        val out = mutableListOf<DoseEvent>()
        db.rawQuery(
            "SELECT payload FROM $TABLE_DOSES ORDER BY takenAt DESC, id DESC LIMIT ?",
            arrayOf(safeLimit.toString()),
        ).use { c ->
            while (c.moveToNext()) out.add(BiohackJsonCodec.decodeDose(c.getString(0)))
        }
        out
    }

    override fun listSchedules(): List<DoseSchedule> = synchronized(lock) {
        val db = helper.readableDatabase
        val stepsBySchedule = mutableMapOf<String, MutableList<TitrationStep>>()
        db.rawQuery(
            "SELECT schedule_id, step_index, dose_amount, dose_unit, interval_hours, duration_days, label " +
                "FROM $TABLE_PK_SCHEDULE_STEPS ORDER BY schedule_id ASC, step_index ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val sid = c.getString(0)
                val step = TitrationStep(
                    stepIndex = c.getInt(1),
                    doseQuantity = DoseQuantity(
                        amount = c.getDouble(2),
                        unit = DoseUnit.fromCodeOrDefault(c.getString(3), DoseUnit.MG),
                    ),
                    intervalHours = c.getDouble(4),
                    durationDays = c.getInt(5),
                    label = c.getString(6) ?: "",
                )
                stepsBySchedule.getOrPut(sid) { mutableListOf() }.add(step)
            }
        }
        val out = mutableListOf<DoseSchedule>()
        db.rawQuery(
            "SELECT id, payload FROM $TABLE_PK_DOSE_SCHEDULES ORDER BY id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                val sid = c.getString(0)
                val decoded = BiohackJsonCodec.decodeSchedule(c.getString(1))
                val relationalSteps = stepsBySchedule[sid]
                out.add(
                    if (!relationalSteps.isNullOrEmpty()) {
                        decoded.copy(steps = relationalSteps)
                    } else {
                        decoded
                    },
                )
            }
        }
        out
    }

    private fun upsertScheduleLocked(db: SQLiteDatabase, schedule: DoseSchedule) {
        val values = ContentValues().apply {
            put("id", schedule.id)
            put("compound_id", schedule.compoundId)
            put("start_epoch_sec", schedule.startEpochSec)
            put("active", if (schedule.active) 1 else 0)
            put("route", schedule.route.name)
            put("formulation", schedule.formulation.name)
            put("note", schedule.note)
            put("payload", BiohackJsonCodec.encodeSchedule(schedule))
        }
        db.insertWithOnConflict(TABLE_PK_DOSE_SCHEDULES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        db.delete(TABLE_PK_SCHEDULE_STEPS, "schedule_id = ?", arrayOf(schedule.id))
        schedule.steps.sortedBy { it.stepIndex }.forEach { step ->
            val stepValues = ContentValues().apply {
                put("schedule_id", schedule.id)
                put("step_index", step.stepIndex)
                put("dose_amount", step.doseQuantity.amount)
                put("dose_unit", step.doseQuantity.unit.name)
                put("interval_hours", step.intervalHours)
                put("duration_days", step.durationDays)
                put("label", step.label)
            }
            db.insertWithOnConflict(TABLE_PK_SCHEDULE_STEPS, null, stepValues, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun upsertSchedule(schedule: DoseSchedule) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateSchedule(schedule, listCustomCompounds())
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            upsertScheduleLocked(db, validated)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun deleteSchedule(id: String): Boolean = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        val changed = try {
            db.delete(TABLE_PK_SCHEDULE_STEPS, "schedule_id = ?", arrayOf(id))
            val removed = db.delete(TABLE_PK_DOSE_SCHEDULES, "id = ?", arrayOf(id)) > 0
            db.setTransactionSuccessful()
            removed
        } finally {
            db.endTransaction()
        }
        changed.also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    override fun listCustomCompounds(): List<PkCompoundSpec> = synchronized(lock) {
        queryPayloads(TABLE_PK_CUSTOM_COMPOUNDS, "id ASC").map(BiohackJsonCodec::decodeCustomCompound)
    }

    private fun upsertCustomCompoundLocked(db: SQLiteDatabase, spec: PkCompoundSpec) {
        val validated = BiohackStoreValidation.validateCustomCompound(spec)
        val values = ContentValues().apply {
            put("id", validated.id)
            put("name", validated.name)
            put("category", validated.category.name)
            put("unit_family", validated.unitFamily.name)
            put("payload", BiohackJsonCodec.encodeCustomCompound(validated))
        }
        db.insertWithOnConflict(TABLE_PK_CUSTOM_COMPOUNDS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun upsertCustomCompound(spec: PkCompoundSpec) = synchronized(lock) {
        upsertCustomCompoundLocked(helper.writableDatabase, spec)
        BiohackMutationSignal.noteCommitted()
    }

    override fun deleteCustomCompound(id: String): Boolean = synchronized(lock) {
        (helper.writableDatabase.delete(TABLE_PK_CUSTOM_COMPOUNDS, "id = ?", arrayOf(id)) > 0).also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    override fun listCompoundOverrides(): List<PkCompoundOverride> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<PkCompoundOverride>()
        db.rawQuery(
            "SELECT compound_id, override_half_life_hours, note, updated_at FROM $TABLE_PK_COMPOUND_OVERRIDES ORDER BY compound_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) {
                out.add(
                    PkCompoundOverride(
                        compoundId = c.getString(0),
                        overrideHalfLifeHours = c.getDouble(1),
                        note = c.getString(2) ?: "",
                        updatedAtEpochSec = c.getLong(3),
                    ),
                )
            }
        }
        out
    }

    override fun getCompoundOverride(compoundId: String): PkCompoundOverride? = synchronized(lock) {
        val normId = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        val db = helper.readableDatabase
        db.rawQuery(
            "SELECT compound_id, override_half_life_hours, note, updated_at FROM $TABLE_PK_COMPOUND_OVERRIDES WHERE LOWER(compound_id) = ? LIMIT 1",
            arrayOf(normId),
        ).use { c ->
            if (c.moveToFirst()) {
                PkCompoundOverride(
                    compoundId = c.getString(0),
                    overrideHalfLifeHours = c.getDouble(1),
                    note = c.getString(2) ?: "",
                    updatedAtEpochSec = c.getLong(3),
                )
            } else {
                null
            }
        }
    }

    private fun upsertCompoundOverrideLocked(db: SQLiteDatabase, override: PkCompoundOverride) {
        val normId = BiohackStoreValidation.normalizeCompoundKey(override.compoundId)
        val values = ContentValues().apply {
            put("compound_id", normId)
            put("override_half_life_hours", override.overrideHalfLifeHours)
            put("note", override.note)
            put("updated_at", override.updatedAtEpochSec)
        }
        // Remove any legacy mixed-case row before inserting normalized lowercase key.
        db.delete(TABLE_PK_COMPOUND_OVERRIDES, "LOWER(compound_id) = ?", arrayOf(normId))
        db.insertWithOnConflict(TABLE_PK_COMPOUND_OVERRIDES, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun upsertCompoundOverride(override: PkCompoundOverride) = synchronized(lock) {
        val validated = BiohackStoreValidation.validateAndNormalizeOverride(override, listCustomCompounds())
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            upsertCompoundOverrideLocked(db, validated)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun restoreCompoundOverride(id: String, applied: PkCompoundOverride?, previous: PkCompoundOverride?) {
        synchronized(lock) {
            if (getCompoundOverride(id) == applied && applied != previous) {
                if (previous == null) deleteCompoundOverride(id) else upsertCompoundOverride(previous)
            }
        }
    }
    override fun deleteCompoundOverride(compoundId: String): Boolean = synchronized(lock) {
        val normId = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        (helper.writableDatabase.delete(TABLE_PK_COMPOUND_OVERRIDES, "LOWER(compound_id) = ?", arrayOf(normId)) > 0).also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    private fun readPresetRow(c: android.database.Cursor): PkPreset = PkPreset(
        id = c.getString(0),
        compoundId = c.getString(1),
        label = c.getString(2),
        mode = PkPresetMode.fromCodeOrDefault(c.getString(3)),
        unitStrengthMg = if (c.isNull(4)) null else c.getDouble(4),
        vialMg = if (c.isNull(5)) null else c.getDouble(5),
        diluentMl = if (c.isNull(6)) null else c.getDouble(6),
        defaultCountOrDose = c.getDouble(7),
        unit = DoseUnit.fromCodeOrDefault(c.getString(8)),
        createdAtEpochSec = c.getLong(9),
    )

    private fun listPresetsLocked(db: SQLiteDatabase, compoundId: String?): List<PkPreset> {
        val out = mutableListOf<PkPreset>()
        val filterKey = compoundId?.takeIf { it.isNotBlank() }?.let(BiohackStoreValidation::normalizeCompoundKey)
        val sql = if (filterKey != null) {
            "SELECT id, compound_id, label, mode, unit_strength_mg, vial_mg, diluent_ml, default_count_or_dose, unit, created_at " +
                "FROM $TABLE_PK_PRESETS WHERE LOWER(compound_id) = ? ORDER BY created_at ASC, id ASC"
        } else {
            "SELECT id, compound_id, label, mode, unit_strength_mg, vial_mg, diluent_ml, default_count_or_dose, unit, created_at " +
                "FROM $TABLE_PK_PRESETS ORDER BY compound_id ASC, created_at ASC, id ASC"
        }
        val args = if (filterKey != null) arrayOf(filterKey) else null
        db.rawQuery(sql, args).use { c ->
            while (c.moveToNext()) out.add(readPresetRow(c))
        }
        return out
    }

    private fun upsertPresetLocked(db: SQLiteDatabase, preset: PkPreset) {
        val normCompoundId = BiohackStoreValidation.normalizeCompoundKey(preset.compoundId)
        val values = ContentValues().apply {
            put("id", preset.id)
            put("compound_id", normCompoundId)
            put("label", preset.label)
            put("mode", preset.mode.name)
            if (preset.unitStrengthMg != null) put("unit_strength_mg", preset.unitStrengthMg) else putNull("unit_strength_mg")
            if (preset.vialMg != null) put("vial_mg", preset.vialMg) else putNull("vial_mg")
            if (preset.diluentMl != null) put("diluent_ml", preset.diluentMl) else putNull("diluent_ml")
            put("default_count_or_dose", preset.defaultCountOrDose)
            put("unit", preset.unit.name)
            put("created_at", preset.createdAtEpochSec)
        }
        db.insertWithOnConflict(TABLE_PK_PRESETS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun listPresets(compoundId: String?): List<PkPreset> = synchronized(lock) {
        listPresetsLocked(helper.readableDatabase, compoundId)
    }

    override fun upsertPreset(preset: PkPreset) = synchronized(lock) {
        upsertPresetLocked(helper.writableDatabase, preset)
        BiohackMutationSignal.noteCommitted()
    }

    override fun deletePreset(id: String): Boolean = synchronized(lock) {
        (helper.writableDatabase.delete(TABLE_PK_PRESETS, "id = ?", arrayOf(id)) > 0).also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    private fun readInventoryRow(c: android.database.Cursor): PkInventoryItem = PkInventoryItem(
        compoundId = c.getString(0),
        unitLabel = c.getString(1),
        remainingAmount = c.getDouble(2),
        lowThreshold = c.getDouble(3),
        updatedAtEpochSec = c.getLong(4),
    )

    private fun getInventoryLocked(db: SQLiteDatabase, compoundId: String): PkInventoryItem? {
        val normKey = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        return db.rawQuery(
            "SELECT compound_id, unit_label, remaining_amount, low_threshold, updated_at " +
                "FROM $TABLE_PK_INVENTORY WHERE LOWER(compound_id) = ? LIMIT 1",
            arrayOf(normKey),
        ).use { c ->
            if (c.moveToFirst()) readInventoryRow(c) else null
        }
    }

    private fun upsertInventoryLocked(db: SQLiteDatabase, item: PkInventoryItem) {
        val normKey = BiohackStoreValidation.normalizeCompoundKey(item.compoundId)
        val values = ContentValues().apply {
            put("compound_id", normKey)
            put("unit_label", item.unitLabel)
            put("remaining_amount", item.remainingAmount.coerceAtLeast(0.0))
            put("low_threshold", item.lowThreshold.coerceAtLeast(0.0))
            put("updated_at", item.updatedAtEpochSec)
        }
        db.delete(TABLE_PK_INVENTORY, "LOWER(compound_id) = ?", arrayOf(normKey))
        db.insertWithOnConflict(TABLE_PK_INVENTORY, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun captureDoseLocked(db: SQLiteDatabase, event: DoseEvent) {
        val before = getInventoryLocked(db, event.compoundId)?.takeUnless { event.sourceKind.isFoodDerived }
        val record = DoseCaptureRecord.atCapture(event, before, listPresetsLocked(db, event.compoundId))
        DoseCaptureLedger.put(db, record)
        if (before != null && record.applied > 0.0) {
            upsertInventoryLocked(db, before.copy(remainingAmount = before.remainingAmount - record.applied))
        }
    }

    private fun invalidateStock(db: SQLiteDatabase, id: String) {
        DoseCaptureLedger.list(db, BiohackStoreValidation.normalizeCompoundKey(id))
            .filter { it.stockBefore != null && !it.counterReplaced }
            .forEach { DoseCaptureLedger.put(db, it.copy(counterReplaced = true)) }
    }

    override fun listInventory(): List<PkInventoryItem> = synchronized(lock) {
        val db = helper.readableDatabase
        val out = mutableListOf<PkInventoryItem>()
        db.rawQuery(
            "SELECT compound_id, unit_label, remaining_amount, low_threshold, updated_at " +
                "FROM $TABLE_PK_INVENTORY ORDER BY compound_id ASC",
            null,
        ).use { c ->
            while (c.moveToNext()) out.add(readInventoryRow(c))
        }
        out
    }

    override fun getInventory(compoundId: String): PkInventoryItem? = synchronized(lock) {
        getInventoryLocked(helper.readableDatabase, compoundId)
    }

    override fun upsertInventory(item: PkInventoryItem) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            if (getInventoryLocked(db, item.compoundId) != item) invalidateStock(db, item.compoundId)
            upsertInventoryLocked(db, item)
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun deleteInventory(compoundId: String): Boolean = synchronized(lock) {
        val normKey = BiohackStoreValidation.normalizeCompoundKey(compoundId)
        val db = helper.writableDatabase
        db.beginTransaction()
        val removed = try {
            invalidateStock(db, normKey)
            val changed = db.delete(TABLE_PK_INVENTORY, "LOWER(compound_id) = ?", arrayOf(normKey)) > 0
            db.setTransactionSuccessful()
            changed
        } finally {
            db.endTransaction()
        }
        removed.also { if (it) BiohackMutationSignal.noteCommitted() }
    }

    override fun listTrials(): List<TrialRecord> = synchronized(lock) {
        queryPayloads(TABLE_TRIALS, "updatedAt DESC").map(BiohackJsonCodec::decodeTrial)
    }

    override fun activeTrial(): TrialRecord? = listTrials().firstOrNull { it.state.isActiveTrial }

    override fun saveTrial(trial: TrialRecord) = synchronized(lock) {
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            val values = ContentValues().apply {
                put("id", trial.protocol.trialId)
                put("updatedAt", trial.transitions.lastOrNull()?.timestampSec ?: trial.protocol.frozenAtEpochSec)
                put("payload", BiohackJsonCodec.encodeTrial(trial))
            }
            db.insertWithOnConflict(TABLE_TRIALS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
            trial.evidence?.let { saveEvidenceLocked(db, it) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    override fun listEvidence(): List<EvidenceEntry> = synchronized(lock) {
        queryPayloads(TABLE_EVIDENCE, "auditedAt DESC").map(BiohackJsonCodec::decodeEvidence)
    }

    override fun saveEvidence(entry: EvidenceEntry) = synchronized(lock) {
        saveEvidenceLocked(helper.writableDatabase, entry)
        BiohackMutationSignal.noteCommitted()
    }

    private fun saveEvidenceLocked(db: SQLiteDatabase, entry: EvidenceEntry) {
        val values = ContentValues().apply {
            put("id", entry.evidenceId)
            put("auditedAt", entry.auditedAtEpochSec)
            put("payload", BiohackJsonCodec.encodeEvidence(entry))
        }
        db.insertWithOnConflict(TABLE_EVIDENCE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    override fun metabolicLog(date: String): MetabolicDayLog? = synchronized(lock) {
        val db = helper.readableDatabase
        db.rawQuery("SELECT payload FROM $TABLE_METABOLIC WHERE id = ?", arrayOf(date)).use { c ->
            if (c.moveToFirst()) BiohackJsonCodec.decodeMetabolic(c.getString(0)) else null
        }
    }

    override fun listMetabolicLogs(): List<MetabolicDayLog> = synchronized(lock) {
        queryPayloads(TABLE_METABOLIC, "id ASC").map(BiohackJsonCodec::decodeMetabolic)
    }

    override fun saveMetabolicLog(log: MetabolicDayLog) = synchronized(lock) {
        upsertPayload(TABLE_METABOLIC, log.date, BiohackJsonCodec.encodeMetabolic(log))
        BiohackMutationSignal.noteCommitted()
    }

    override fun listSailingSessions(): List<StoredSailingSession> = synchronized(lock) {
        queryPayloads(TABLE_SAILING, "startedAt DESC").map(BiohackJsonCodec::decodeSailing)
    }

    override fun saveSailingSession(session: StoredSailingSession) = synchronized(lock) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("id", session.report.sessionId)
            put("startedAt", session.report.startedAtSec)
            put("payload", BiohackJsonCodec.encodeSailing(session))
        }
        db.insertWithOnConflict(TABLE_SAILING, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        BiohackMutationSignal.noteCommitted()
    }

    override fun listBiomarkerPanels(): List<BiomarkerPanel> = synchronized(lock) {
        queryPayloads(TABLE_BIOMARKERS, "panelDate ASC").map(BiohackJsonCodec::decodePanel)
    }

    override fun saveBiomarkerPanel(panel: BiomarkerPanel) = synchronized(lock) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("id", panel.panelId)
            put("panelDate", panel.date)
            put("payload", BiohackJsonCodec.encodePanel(panel))
        }
        db.insertWithOnConflict(TABLE_BIOMARKERS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        BiohackMutationSignal.noteCommitted()
    }

    override fun exportBackupJson(nowMs: Long): String = synchronized(lock) {
        BiohackJsonCodec.exportVaultJson(
            nowMs = nowMs,
            stack = queryPayloads(TABLE_STACK, "id ASC").map(BiohackJsonCodec::decodeStack),
            doses = queryPayloads(TABLE_DOSES, "takenAt ASC, id ASC").map(BiohackJsonCodec::decodeDose),
            protocols = queryPayloads(TABLE_TRIALS, "id ASC").map(BiohackJsonCodec::decodeTrial),
            evidenceLedger = queryPayloads(TABLE_EVIDENCE, "id ASC").map(BiohackJsonCodec::decodeEvidence),
            metabolicLogs = queryPayloads(TABLE_METABOLIC, "id ASC").map(BiohackJsonCodec::decodeMetabolic),
            sailingSessions = queryPayloads(TABLE_SAILING, "id ASC").map(BiohackJsonCodec::decodeSailing),
            biomarkerPanels = queryPayloads(TABLE_BIOMARKERS, "panelDate ASC, id ASC").map(BiohackJsonCodec::decodePanel),
            schedules = listSchedules(),
            customCompounds = listCustomCompounds(),
            compoundOverrides = listCompoundOverrides(),
            doseNotes = listAllDoseNotes(),
            foodSuppressions = listFoodSuppressions(),
            presets = listPresets(),
            inventory = listInventory(),
            recoveries = recoveries(),
            capturePayloads = DoseCaptureLedger.list(helper.readableDatabase).map { it.json() },
            rawDoses = queryPayloads(TABLE_DOSES, "id ASC").associateBy { JSONObject(it).getString("id") },
        )
    }

    override fun importBackupJson(json: String): BiohackRestoreSummary {
        // Parse & verify SHA-256 strictly BEFORE touching SQLite so tampered files never corrupt rows.
        val parsed = BiohackJsonCodec.parseAndVerifyVaultJson(json)
        synchronized(lock) {
            val db = helper.writableDatabase
            db.beginTransaction()
            try {
                // The vault file wins: its doses, notes, supply and capture records replace what is on the phone.
                val kept = parsed.captures.mapTo(HashSet()) { it.original.id }
                parsed.doses.forEach { d -> if (d.id !in kept) db.delete("pk_dose_captures", "id = ?", arrayOf(d.id)) }
                // A dose the file says was removed is removed here too, with its notes.
                parsed.captures.filter { it.retirement != null }.forEach { r ->
                    db.delete(TABLE_PK_DOSE_NOTES, "dose_id = ?", arrayOf(r.original.id))
                    db.delete(TABLE_DOSES, "id = ?", arrayOf(r.original.id))
                }
                // Supply is the file's number: doses newer than the file must not give back more than they took.
                parsed.inventory.forEach { invalidateStock(db, it.compoundId) }
                // Pending actions are not imported: an Undo offer from another phone means nothing here.
                parsed.captures.forEach { DoseCaptureLedger.put(db, it) }
                parsed.stack.forEach { item ->
                    val values = ContentValues().apply {
                        put("id", item.id)
                        put("payload", BiohackJsonCodec.encodeStack(item))
                    }
                    db.insertWithOnConflict(TABLE_STACK, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                parsed.doses.forEach { event ->
                    PkFoodSyncEngine.protectImportedSource(this, event)
                    val values = doseContentValues(event).apply { put("payload", parsed.rawDoses.getValue(event.id)) }
                    if (db.update(TABLE_DOSES, values, "id = ?", arrayOf(event.id)) == 0) db.insertOrThrow(TABLE_DOSES, null, values)
                }
                parsed.doseNotes.forEach { note ->
                    if (getDoseByIdLocked(db, note.doseId) != null) {
                        db.insertWithOnConflict(
                            TABLE_PK_DOSE_NOTES,
                            null,
                            doseNoteContentValues(note),
                            SQLiteDatabase.CONFLICT_REPLACE,
                        )
                    }
                }
                parsed.foodSuppressions.forEach { suppression ->
                    suppressExternalRefLocked(
                        db = db,
                        externalRefId = suppression.externalRefId,
                        reason = suppression.reason,
                        suppressedAtEpochSec = suppression.suppressedAtEpochSec,
                    )
                }
                parsed.customCompounds.forEach { spec -> upsertCustomCompoundLocked(db, spec) }
                parsed.schedules.forEach { schedule -> upsertScheduleLocked(db, schedule) }
                parsed.compoundOverrides.forEach { ov -> upsertCompoundOverrideLocked(db, ov) }
                parsed.presets.forEach { preset -> upsertPresetLocked(db, preset) }
                parsed.inventory.forEach { item -> upsertInventoryLocked(db, item) }
                parsed.protocols.forEach { trial ->
                    val values = ContentValues().apply {
                        put("id", trial.protocol.trialId)
                        put("updatedAt", trial.transitions.lastOrNull()?.timestampSec ?: trial.protocol.frozenAtEpochSec)
                        put("payload", BiohackJsonCodec.encodeTrial(trial))
                    }
                    db.insertWithOnConflict(TABLE_TRIALS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                    trial.evidence?.let { saveEvidenceLocked(db, it) }
                }
                parsed.evidenceLedger.forEach { entry -> saveEvidenceLocked(db, entry) }
                parsed.metabolicLogs.forEach { log ->
                    val values = ContentValues().apply {
                        put("id", log.date)
                        put("payload", BiohackJsonCodec.encodeMetabolic(log))
                    }
                    db.insertWithOnConflict(TABLE_METABOLIC, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                parsed.sailingSessions.forEach { session ->
                    val values = ContentValues().apply {
                        put("id", session.report.sessionId)
                        put("startedAt", session.report.startedAtSec)
                        put("payload", BiohackJsonCodec.encodeSailing(session))
                    }
                    db.insertWithOnConflict(TABLE_SAILING, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                parsed.biomarkerPanels.forEach { panel ->
                    val values = ContentValues().apply {
                        put("id", panel.panelId)
                        put("panelDate", panel.date)
                        put("payload", BiohackJsonCodec.encodePanel(panel))
                    }
                    db.insertWithOnConflict(TABLE_BIOMARKERS, null, values, SQLiteDatabase.CONFLICT_REPLACE)
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
            BiohackMutationSignal.noteCommitted()
        }
        return BiohackRestoreSummary(
            schemaVersion = parsed.schemaVersion,
            exportedAtMs = parsed.exportedAtMs,
            stackCount = parsed.stack.size,
            doseCount = parsed.doses.size,
            protocolCount = parsed.protocols.size,
            observationCount = parsed.observationCount,
            evidenceCount = parsed.evidenceLedger.size,
            metabolicCount = parsed.metabolicLogs.size,
            sailingCount = parsed.sailingSessions.size,
            biomarkerPanelCount = parsed.biomarkerPanels.size,
            scheduleCount = parsed.schedules.size,
            customCompoundCount = parsed.customCompounds.size,
            compoundOverrideCount = parsed.compoundOverrides.size,
            doseNoteCount = parsed.doseNotes.size,
            foodSuppressionCount = parsed.foodSuppressions.size,
            presetCount = parsed.presets.size,
            inventoryCount = parsed.inventory.size,
        )
    }

    override fun runMaintenance(): DbMaintenanceResult = synchronized(lock) {
        SqliteMaintenance.run(helper.writableDatabase, dbName)
    }

    override fun snapshotTo(staged: File): Boolean = synchronized(lock) {
        if (!dbFile.isFile || dbFile.length() == 0L) return@synchronized false
        staged.parentFile?.mkdirs()
        if (staged.exists()) staged.delete()
        val db = helper.writableDatabase
        // SQLite VACUUM INTO requires SQLite >= 3.27.0 (Android 11 / API 30+). On API 26–29 (or if
        // SQLite reports VACUUM INTO unsupported), fall back under lock to WAL TRUNCATE + copy.
        val useVacuumInto = !forceLegacySnapshotFallback && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        if (useVacuumInto) {
            try {
                db.execSQL("VACUUM INTO ?", arrayOf(staged.absolutePath))
                return@synchronized staged.isFile && staged.length() >= 16L
            } catch (e: SQLiteException) {
                staged.delete()
                if (!isVacuumIntoUnsupported(e)) throw e
            } catch (e: Exception) {
                staged.delete()
                throw e
            }
        }
        return@synchronized snapshotViaCheckpointCopyLocked(db, staged)
    }

    private fun snapshotViaCheckpointCopyLocked(db: SQLiteDatabase, staged: File): Boolean {
        try {
            db.rawQuery("PRAGMA wal_checkpoint(TRUNCATE)", null).use { c ->
                check(c.moveToFirst() && c.getInt(0) == 0) { "Biohack WAL checkpoint busy" }
            }
            dbFile.copyTo(staged, overwrite = true)
            return staged.isFile && staged.length() >= 16L
        } catch (e: Exception) {
            staged.delete()
            throw e
        }
    }

    private fun isVacuumIntoUnsupported(e: SQLiteException): Boolean {
        val msg = e.message.orEmpty().lowercase(Locale.US)
        return msg.contains("near \"into\"") || msg.contains("syntax error") || msg.contains("not supported")
    }

    override fun readTwinStateJson(key: String): String? = synchronized(lock) {
        if (key.isBlank()) return@synchronized null
        return@synchronized try {
            helper.readableDatabase.rawQuery(
                "SELECT payload_json FROM $TABLE_GOOSE_TWIN_STATE WHERE state_key = ? LIMIT 1",
                arrayOf(key),
            ).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }
        } catch (_: SQLiteException) {
            null
        }
    }

    override fun writeTwinStateJson(
        payloadJson: String,
        updatedEpochSec: Long,
        schemaVersion: Int,
        key: String,
    ) = synchronized(lock) {
        require(key.isNotBlank()) { "twin state_key must not be blank" }
        val db = helper.writableDatabase
        ensureTwinStateTable(db)
        val values = ContentValues().apply {
            put("state_key", key)
            put("schema_version", schemaVersion.coerceAtLeast(1))
            put("payload_json", payloadJson)
            put("updated_epoch_sec", updatedEpochSec)
        }
        db.insertWithOnConflict(TABLE_GOOSE_TWIN_STATE, null, values, SQLiteDatabase.CONFLICT_REPLACE)
        Unit
    }

    override fun clearAll() = synchronized(lock) {
        val db = helper.writableDatabase
        ensureTwinStateTable(db)
        db.beginTransaction()
        try {
            listOf(
                "pk_dose_captures",
                "pk_intake_recovery",
                TABLE_STACK,
                TABLE_PK_DOSE_NOTES,
                TABLE_DOSES,
                TABLE_PK_FOOD_SUPPRESSIONS,
                TABLE_PK_SCHEDULE_STEPS,
                TABLE_PK_DOSE_SCHEDULES,
                TABLE_PK_CUSTOM_COMPOUNDS,
                TABLE_PK_COMPOUND_OVERRIDES,
                TABLE_PK_PRESETS,
                TABLE_PK_INVENTORY,
                TABLE_TRIALS,
                TABLE_EVIDENCE,
                TABLE_METABOLIC,
                TABLE_SAILING,
                TABLE_BIOMARKERS,
                TABLE_GOOSE_TWIN_STATE,
            ).forEach { db.delete(it, null, null) }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        BiohackMutationSignal.noteCommitted()
    }

    internal fun <T> replaceDatabase(action: () -> T): T = synchronized(lock) {
        helper.close()
        action()
    }

    override fun close() = synchronized(lock) { helper.close() }

    private fun upsertPayload(table: String, id: String, payload: String) {
        val db = helper.writableDatabase
        val values = ContentValues().apply {
            put("id", id)
            put("payload", payload)
        }
        db.insertWithOnConflict(table, null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun queryPayloads(table: String, orderBy: String): List<String> {
        val db = helper.readableDatabase
        val out = mutableListOf<String>()
        db.rawQuery("SELECT payload FROM $table ORDER BY $orderBy", null).use { c ->
            while (c.moveToNext()) out.add(c.getString(0))
        }
        return out
    }

    private class OpenHelper(context: Context, dbName: String) :
        SQLiteOpenHelper(context, dbName, null, DB_VERSION) {

        override fun onConfigure(db: SQLiteDatabase) {
            super.onConfigure(db)
            db.setForeignKeyConstraintsEnabled(true)
        }

        override fun onOpen(db: SQLiteDatabase) {
            super.onOpen(db)
            if (!db.isReadOnly) {
                ensureTwinStateTable(db)
                backfillMissingDoseUtcOffsets(db)
            }
        }

        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE $TABLE_STACK (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL(
                "CREATE TABLE $TABLE_DOSES (" +
                    "id TEXT PRIMARY KEY, " +
                    "takenAt INTEGER NOT NULL, " +
                    "payload TEXT NOT NULL, " +
                    "dose_amount REAL, " +
                    "dose_unit TEXT NOT NULL DEFAULT 'MG', " +
                    "route TEXT NOT NULL DEFAULT 'ORAL', " +
                    "formulation TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE', " +
                    "fed_state TEXT NOT NULL DEFAULT 'AUTO', " +
                    "schedule_id TEXT, " +
                    "dose_unknown INTEGER NOT NULL DEFAULT 0, " +
                    "note TEXT NOT NULL DEFAULT '', " +
                    "override_half_life_hours REAL, " +
                    "source_kind TEXT NOT NULL DEFAULT 'MANUAL', " +
                    "external_ref_id TEXT, " +
                    "user_modified INTEGER NOT NULL DEFAULT 0" +
                    ")",
            )
            db.execSQL("CREATE INDEX idx_doses_takenAt ON $TABLE_DOSES(takenAt)")
            db.execSQL("CREATE TABLE $TABLE_TRIALS (id TEXT PRIMARY KEY, updatedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE $TABLE_EVIDENCE (id TEXT PRIMARY KEY, auditedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE $TABLE_METABOLIC (id TEXT PRIMARY KEY, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE $TABLE_SAILING (id TEXT PRIMARY KEY, startedAt INTEGER NOT NULL, payload TEXT NOT NULL)")
            db.execSQL("CREATE TABLE $TABLE_BIOMARKERS (id TEXT PRIMARY KEY, panelDate TEXT NOT NULL, payload TEXT NOT NULL)")
            createV2PkTablesAndIndexes(db)
            createV3PkTablesAndIndexes(db)
            createV4PkTablesAndIndexes(db)
            DoseCaptureLedger.create(db)
            ensureTwinStateTable(db)
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
            if (oldVersion < 2) {
                upgradeV1ToV2(db)
            }
            if (oldVersion < 3) {
                upgradeV2ToV3(db)
            }
            if (oldVersion < 4) {
                createV4PkTablesAndIndexes(db)
            }
            if (oldVersion < 5) DoseCaptureLedger.create(db)
        }

        private fun createV4PkTablesAndIndexes(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_PRESETS (" +
                    "id TEXT PRIMARY KEY, " +
                    "compound_id TEXT NOT NULL, " +
                    "label TEXT NOT NULL, " +
                    "mode TEXT NOT NULL, " +
                    "unit_strength_mg REAL, " +
                    "vial_mg REAL, " +
                    "diluent_ml REAL, " +
                    "default_count_or_dose REAL NOT NULL, " +
                    "unit TEXT NOT NULL DEFAULT 'MG', " +
                    "created_at INTEGER NOT NULL DEFAULT 0" +
                    ")",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_pk_presets_compound " +
                    "ON $TABLE_PK_PRESETS(compound_id, created_at)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_INVENTORY (" +
                    "compound_id TEXT PRIMARY KEY, " +
                    "unit_label TEXT NOT NULL, " +
                    "remaining_amount REAL NOT NULL, " +
                    "low_threshold REAL NOT NULL DEFAULT 0.0, " +
                    "updated_at INTEGER NOT NULL DEFAULT 0" +
                    ")",
            )
        }

        private fun upgradeV2ToV3(db: SQLiteDatabase) {
            val existingCols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info($TABLE_DOSES)", null).use { c ->
                while (c.moveToNext()) {
                    existingCols.add(c.getString(1).lowercase(Locale.US))
                }
            }
            val additiveCols = listOf(
                "source_kind" to "TEXT NOT NULL DEFAULT 'MANUAL'",
                "external_ref_id" to "TEXT",
                "user_modified" to "INTEGER NOT NULL DEFAULT 0",
            )
            for ((colName, colDef) in additiveCols) {
                if (colName !in existingCols) {
                    db.execSQL("ALTER TABLE $TABLE_DOSES ADD COLUMN $colName $colDef")
                }
            }

            val rowsToBackfill = mutableListOf<Pair<String, String>>()
            db.rawQuery("SELECT id, payload FROM $TABLE_DOSES", null).use { c ->
                while (c.moveToNext()) {
                    rowsToBackfill.add(c.getString(0) to c.getString(1))
                }
            }
            for ((rowId, payloadJson) in rowsToBackfill) {
                val decoded = try {
                    BiohackJsonCodec.decodeDose(payloadJson)
                } catch (_: Exception) {
                    continue
                }
                val values = ContentValues().apply {
                    put("source_kind", decoded.sourceKind.name)
                    if (decoded.externalRefId != null) {
                        put("external_ref_id", decoded.externalRefId)
                    } else {
                        putNull("external_ref_id")
                    }
                    put("user_modified", if (decoded.userModified) 1 else 0)
                }
                db.update(TABLE_DOSES, values, "id = ?", arrayOf(rowId))
            }

            createV3PkTablesAndIndexes(db)
        }

        private fun createV3PkTablesAndIndexes(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE UNIQUE INDEX IF NOT EXISTS idx_doses_external_ref " +
                    "ON $TABLE_DOSES(external_ref_id) WHERE external_ref_id IS NOT NULL",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_DOSE_NOTES (" +
                    "id TEXT PRIMARY KEY, " +
                    "dose_id TEXT NOT NULL, " +
                    "recorded_at INTEGER NOT NULL, " +
                    "mood TEXT, " +
                    "intensity INTEGER, " +
                    "tags_json TEXT NOT NULL DEFAULT '[]', " +
                    "text TEXT NOT NULL DEFAULT '', " +
                    "FOREIGN KEY (dose_id) REFERENCES $TABLE_DOSES(id) ON DELETE CASCADE" +
                    ")",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_pk_dose_notes_dose_time " +
                    "ON $TABLE_PK_DOSE_NOTES(dose_id, recorded_at)",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_FOOD_SUPPRESSIONS (" +
                    "external_ref_id TEXT PRIMARY KEY, " +
                    "reason TEXT NOT NULL, " +
                    "suppressed_at INTEGER NOT NULL" +
                    ")",
            )
        }

        private fun upgradeV1ToV2(db: SQLiteDatabase) {
            val existingCols = mutableSetOf<String>()
            db.rawQuery("PRAGMA table_info($TABLE_DOSES)", null).use { c ->
                while (c.moveToNext()) {
                    existingCols.add(c.getString(1).lowercase(Locale.US))
                }
            }
            val additiveCols = listOf(
                "dose_amount" to "REAL",
                "dose_unit" to "TEXT NOT NULL DEFAULT 'MG'",
                "route" to "TEXT NOT NULL DEFAULT 'ORAL'",
                "formulation" to "TEXT NOT NULL DEFAULT 'IMMEDIATE_RELEASE'",
                "fed_state" to "TEXT NOT NULL DEFAULT 'AUTO'",
                "schedule_id" to "TEXT",
                "dose_unknown" to "INTEGER NOT NULL DEFAULT 0",
                "note" to "TEXT NOT NULL DEFAULT ''",
                "override_half_life_hours" to "REAL",
            )
            for ((colName, colDef) in additiveCols) {
                if (colName !in existingCols) {
                    db.execSQL("ALTER TABLE $TABLE_DOSES ADD COLUMN $colName $colDef")
                }
            }

            // Backfill additive SQLite columns from existing v1 JSON payloads without touching id/takenAt/payload.
            val rowsToBackfill = mutableListOf<Pair<String, String>>()
            db.rawQuery("SELECT id, payload FROM $TABLE_DOSES", null).use { c ->
                while (c.moveToNext()) {
                    rowsToBackfill.add(c.getString(0) to c.getString(1))
                }
            }
            for ((rowId, payloadJson) in rowsToBackfill) {
                val decoded = try {
                    BiohackJsonCodec.decodeDose(payloadJson)
                } catch (_: Exception) {
                    continue
                }
                val values = ContentValues().apply {
                    put("dose_amount", decoded.doseAmount)
                    put("dose_unit", decoded.doseUnit.name)
                    put("route", decoded.route.name)
                    put("formulation", decoded.formulation.name)
                    put("fed_state", decoded.fedState.name)
                    if (decoded.scheduleId != null) put("schedule_id", decoded.scheduleId) else putNull("schedule_id")
                    put("dose_unknown", if (decoded.doseUnknown) 1 else 0)
                    put("note", decoded.note)
                    if (decoded.overrideHalfLifeHours != null) {
                        put("override_half_life_hours", decoded.overrideHalfLifeHours)
                    } else {
                        putNull("override_half_life_hours")
                    }
                }
                db.update(TABLE_DOSES, values, "id = ?", arrayOf(rowId))
            }

            createV2PkTablesAndIndexes(db)
        }

        private fun createV2PkTablesAndIndexes(db: SQLiteDatabase) {
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_doses_schedule_takenAt ON $TABLE_DOSES(schedule_id, takenAt)")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_CUSTOM_COMPOUNDS (" +
                    "id TEXT PRIMARY KEY, " +
                    "name TEXT NOT NULL, " +
                    "category TEXT NOT NULL, " +
                    "unit_family TEXT NOT NULL, " +
                    "payload TEXT NOT NULL" +
                    ")",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_COMPOUND_OVERRIDES (" +
                    "compound_id TEXT PRIMARY KEY, " +
                    "override_half_life_hours REAL NOT NULL, " +
                    "note TEXT NOT NULL DEFAULT '', " +
                    "updated_at INTEGER NOT NULL DEFAULT 0" +
                    ")",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_DOSE_SCHEDULES (" +
                    "id TEXT PRIMARY KEY, " +
                    "compound_id TEXT NOT NULL, " +
                    "start_epoch_sec INTEGER NOT NULL, " +
                    "active INTEGER NOT NULL, " +
                    "route TEXT NOT NULL, " +
                    "formulation TEXT NOT NULL, " +
                    "note TEXT NOT NULL DEFAULT '', " +
                    "payload TEXT NOT NULL" +
                    ")",
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_PK_SCHEDULE_STEPS (" +
                    "schedule_id TEXT NOT NULL, " +
                    "step_index INTEGER NOT NULL, " +
                    "dose_amount REAL NOT NULL, " +
                    "dose_unit TEXT NOT NULL, " +
                    "interval_hours REAL NOT NULL, " +
                    "duration_days INTEGER NOT NULL, " +
                    "label TEXT NOT NULL DEFAULT '', " +
                    "PRIMARY KEY (schedule_id, step_index), " +
                    "FOREIGN KEY (schedule_id) REFERENCES $TABLE_PK_DOSE_SCHEDULES(id) ON DELETE CASCADE" +
                    ")",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_pk_schedules_compound_active " +
                    "ON $TABLE_PK_DOSE_SCHEDULES(compound_id, active)",
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS idx_pk_schedule_steps_schedule " +
                    "ON $TABLE_PK_SCHEDULE_STEPS(schedule_id, step_index)",
            )
        }
    }

    companion object {
        const val DEFAULT_DB_NAME = "goose_biohack.sqlite"
        internal const val DB_VERSION = 5
        private const val TABLE_STACK = "stack_items"
        private const val TABLE_DOSES = "dose_logs"
        private const val TABLE_TRIALS = "trials"
        private const val TABLE_EVIDENCE = "evidence_ledger"
        private const val TABLE_METABOLIC = "metabolic_logs"
        private const val TABLE_SAILING = "sailing_sessions"
        private const val TABLE_BIOMARKERS = "biomarker_panels"
        internal const val TABLE_PK_CUSTOM_COMPOUNDS = "pk_custom_compounds"
        internal const val TABLE_PK_COMPOUND_OVERRIDES = "pk_compound_overrides"
        internal const val TABLE_PK_DOSE_SCHEDULES = "pk_dose_schedules"
        internal const val TABLE_PK_SCHEDULE_STEPS = "pk_schedule_steps"
        internal const val TABLE_PK_DOSE_NOTES = "pk_dose_notes"
        internal const val TABLE_PK_FOOD_SUPPRESSIONS = "pk_food_suppressions"
        internal const val TABLE_PK_PRESETS = "pk_presets"
        internal const val TABLE_PK_INVENTORY = "pk_inventory"
        internal const val TABLE_GOOSE_TWIN_STATE = "goose_twin_state"

        internal fun ensureTwinStateTable(db: SQLiteDatabase) {
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS $TABLE_GOOSE_TWIN_STATE (" +
                    "state_key TEXT PRIMARY KEY NOT NULL, " +
                    "schema_version INTEGER NOT NULL DEFAULT 1, " +
                    "payload_json TEXT NOT NULL, " +
                    "updated_epoch_sec INTEGER NOT NULL" +
                    ")",
            )
        }

        internal fun backfillMissingDoseUtcOffsets(
            db: SQLiteDatabase,
            zone: ZoneId = ZoneId.systemDefault(),
        ) {
            val pending = mutableListOf<Pair<String, String>>()
            db.rawQuery("SELECT id, takenAt, payload FROM $TABLE_DOSES", null).use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0)
                    val takenAt = c.getLong(1)
                    val obj = try {
                        JSONObject(c.getString(2))
                    } catch (_: Exception) {
                        continue
                    }
                    if (!obj.has("utcOffsetSeconds") || obj.isNull("utcOffsetSeconds")) {
                        // Legacy backfill assumes the device is still in each dose's capture timezone at upgrade time.
                        obj.put("utcOffsetSeconds", captureOffsetSeconds(takenAt, zone))
                        pending.add(id to obj.toString())
                    }
                }
            }
            if (pending.isEmpty()) return
            db.beginTransaction()
            try {
                val values = ContentValues(1)
                for ((id, updatedPayload) in pending) {
                    values.put("payload", updatedPayload)
                    db.update(TABLE_DOSES, values, "id = ?", arrayOf(id))
                }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }
}

/**
 * Process-wide offline holder for [BiohackStore] plus strictly synthetic demo seeding
 * (active ONLY in the `demo` build flavor when empty; zero personal data).
 */
object BiohackStoreProvider {
    @Volatile
    private var instance: SqliteBiohackStore? = null

    fun get(context: Context): BiohackStore {
        val owner = context.applicationContext
        instance?.takeIf { it.ownerContext === owner }?.let { return it }
        return synchronized(this) {
            instance?.takeIf { it.ownerContext === owner } ?: SqliteBiohackStore(owner).also { store ->
                ensureDefaultStack(store)
                instance?.close()
                instance = store
            }
        }
    }

    internal suspend fun saveDose(context: Context, dose: DoseEvent, editing: Boolean) = withContext(Dispatchers.IO) {
        val store = get(context)
        if (editing) store.updateDose(dose) else store.logDose(dose)
    }

    internal suspend fun deleteDose(context: Context, id: String, ticket: String, journalOnly: Boolean) =
        withContext(Dispatchers.IO) {
            check(get(context).deleteDoseForUndo(id, ticket, journalOnly)) { "The dose could not be deleted." }
        }

    internal suspend fun <T> changeJournal(context: Context, change: (BiohackStore) -> T): T =
        withContext(Dispatchers.IO) { change(get(context)) }

    internal suspend fun <T> readPendingRecovery(context: Context, read: (BiohackStore, CoroutineDispatcher) -> List<T>): List<T> =
        withContext(Dispatchers.IO) {
            val file = context.getDatabasePath(SqliteBiohackStore.DEFAULT_DB_NAME)
            if (!file.isFile) return@withContext emptyList()
            val pending = SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                db.version >= 5 && db.rawQuery("SELECT 1 FROM pk_intake_recovery LIMIT 1", null).use { it.moveToFirst() }
            }
            if (pending) read(get(context), Dispatchers.IO) else emptyList()
        }

    internal fun <T> replaceMountedDatabase(action: () -> T): T = synchronized(this) {
        val mounted = instance
        if (mounted == null) action() else mounted.replaceDatabase(action)
    }

    fun ensureDefaultStack(store: BiohackStore) {
        if (store.listStack().isNotEmpty()) return
        listOf(
            StackCompound("magnesium_l_threonate", "Mg L-Threonate", 144.0, 6.0, "45m pre-bed"),
            StackCompound("l_theanine", "L-Theanine", 200.0, 1.2, "AM / pre-bed"),
            StackCompound("creatine", "Creatine", 5000.0, 3.0, "Post-session"),
            StackCompound("omega_3", "Omega-3 EPA/DHA", 2000.0, 12.0, "With meal"),
            StackCompound("caffeine", "Caffeine", 100.0, Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS, "Before 2 PM"),
        ).forEach(store::upsertStackCompound)
    }

    /**
     * Seeds strictly synthetic fixtures for Demo flavor exploration (zero real user rows).
     */
    /** A seeded dose is kept only when its planned time has passed: one still ahead of the clock is dropped, never moved. */
    internal fun demoDoseHasHappened(plannedEpochSec: Long, nowSec: Long = java.time.Instant.now().epochSecond): Boolean =
        plannedEpochSec <= nowSec - 300L

    fun seedSyntheticDemoIfEmpty(store: BiohackStore, today: LocalDate) {
        ensureDefaultStack(store)
        val zone = ZoneId.systemDefault()
        val nowSec = today.atTime(15, 0).atZone(zone).toEpochSecond()

        if (store.listTrials().isEmpty()) {
            // Active synthetic trial T-104 in ACTIVE_STACK
            var active = Nof1ProtocolEngine.createFrozenTrial(
                trialId = "T-104",
                hypothesisId = "H-104",
                hypothesisStatement = "144 mg Mg L-Threonate 45m pre-bed increases nocturnal HRV by >= 3 ms",
                competingHypothesis = "H0: Seasonal HRV trend or training deload accounts for shift",
                compound = "Mg L-Threonate",
                doseMg = 144.0,
                timingRule = "45 min pre-bed",
                primaryMetric = PrimaryMetric.HRV_MS,
                expectedDirection = EffectDirection.INCREASE,
                baselineDaysRequired = 7,
                activeDaysRequired = 14,
                washoutDays = 7,
                frozenAtEpochSec = nowSec - 16L * 86400L,
            )
            active = Nof1ProtocolEngine.beginBaselineGate(active, nowSec - 15L * 86400L)
            for (d in 15 downTo 9) {
                val date = today.minusDays(d.toLong()).toString()
                active = Nof1ProtocolEngine.recordObservation(
                    active,
                    DailyTrialObservation(date, 66.0 + sin(d.toDouble()) * 2.5, doseTaken = false),
                )
            }
            active = Nof1ProtocolEngine.startActiveStack(active, nowSec - 8L * 86400L)
            for (d in 8 downTo 1) {
                val date = today.minusDays(d.toLong()).toString()
                active = Nof1ProtocolEngine.recordObservation(
                    active,
                    DailyTrialObservation(date, 72.0 + sin(d.toDouble()) * 2.0, doseTaken = true),
                )
            }
            store.saveTrial(active)

            // Synthetic Evidence Ledger entries (CONFIRMED, NEGATIVE preserved, CONFOUNDED)
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-101",
                    trialId = "T-101",
                    hypothesisId = "H-101",
                    compound = "Late Caffeine Cutoff (12 PM)",
                    doseMg = 100.0,
                    primaryMetric = PrimaryMetric.DEEP_SLEEP_MIN,
                    expectedDirection = EffectDirection.INCREASE,
                    verdict = ProtocolState.CONFIRMED,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.DEEP_SLEEP_MIN,
                        pointEstimate = 16.4,
                        ciLower95 = 9.2,
                        ciUpper95 = 23.1,
                        baselineMeanResidual = -1.0,
                        activeMeanResidual = 15.4,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 10.0,
                    ),
                    adherencePct = 92.9,
                    confounderOverlapPct = 7.1,
                    observedConfounders = emptySet(),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 45L * 86400L,
                    rationale = "Detrended effect +16.4 min (95% CI [+9.2, +23.1]) exceeded practical threshold.",
                ),
            )
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-102",
                    trialId = "T-102",
                    hypothesisId = "H-102",
                    compound = "Tart Cherry Extract",
                    doseMg = 480.0,
                    primaryMetric = PrimaryMetric.HRV_MS,
                    expectedDirection = EffectDirection.INCREASE,
                    verdict = ProtocolState.NEGATIVE,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.HRV_MS,
                        pointEstimate = -0.8,
                        ciLower95 = -3.4,
                        ciUpper95 = 1.4,
                        baselineMeanResidual = 0.2,
                        activeMeanResidual = -0.6,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 3.0,
                    ),
                    adherencePct = 100.0,
                    confounderOverlapPct = 0.0,
                    observedConfounders = emptySet(),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 30L * 86400L,
                    rationale = "Preserved negative result: CI ruled out >= 3 ms HRV benefit.",
                ),
            )
            store.saveEvidence(
                EvidenceEntry(
                    evidenceId = "E-103",
                    trialId = "T-103",
                    hypothesisId = "H-103",
                    compound = "Glycine 3g",
                    doseMg = 3000.0,
                    primaryMetric = PrimaryMetric.RHR_BPM,
                    expectedDirection = EffectDirection.DECREASE,
                    verdict = ProtocolState.CONFOUNDED,
                    effect = BlockBootstrapResult(
                        metric = PrimaryMetric.RHR_BPM,
                        pointEstimate = 2.1,
                        ciLower95 = -0.5,
                        ciUpper95 = 4.6,
                        baselineMeanResidual = 0.0,
                        activeMeanResidual = 2.1,
                        baselineCount = 14,
                        activeCount = 14,
                        blockLengthDays = 3,
                        bootstrapIterations = 2000,
                        practicalThreshold = 1.5,
                    ),
                    adherencePct = 85.7,
                    confounderOverlapPct = 35.7,
                    observedConfounders = setOf(ConfounderType.LATE_MEAL, ConfounderType.ALCOHOL),
                    washoutCleanDays = 7,
                    auditedAtEpochSec = nowSec - 20L * 86400L,
                    rationale = "Confounder overlap 35.7% exceeded 25% cap (Late Meal, Alcohol).",
                ),
            )
        }

        if (store.listSailingSessions().isEmpty()) {
            val start = nowSec - 2 * 86400L
            val samples = (0 until 10800 step 10).map { offset ->
                val drift = (offset / 10800.0) * 14.0
                val inBurst = (offset % 1800) in 900..940
                val bpm = if (inBurst) 166.0 + (offset % 9) else 118.0 + drift + sin(offset / 120.0) * 4.0
                HrRrSample(start + offset, bpm)
            }
            val report = SailingTelemetryEngine.analyze(
                sessionId = "sail_demo_01",
                title = "Harbor Regatta Leg · Sample",
                hrSamples = samples,
                maxHr = 190,
                ambientTempC = 26.0,
                priorDailyLoads = List(20) { 145.0 },
            )
            val burstThresholdBpm = 190.0 * 0.80
            val preview = samples.chunked(15).map { chunk ->
                val chunkPeak = chunk.maxOf { it.bpm }
                if (chunkPeak >= burstThresholdBpm) chunkPeak else chunk.map { it.bpm }.average()
            }
            store.saveSailingSession(StoredSailingSession(report, preview))
        }

        if (store.listBiomarkerPanels().isEmpty()) {
            val syntheticCsv = """
                date,marker,value,unit,lab
                2026-05-12,ApoB,104,mg/dL,Baseline panel
                2026-05-12,hs-CRP,1.4,mg/L,Baseline panel
                2026-05-12,Ferritin,82,ng/mL,Baseline panel
                2026-05-12,Vitamin D,38,ng/mL,Baseline panel
                2026-05-12,Free Testosterone,132,pg/mL,Baseline panel
                2026-05-12,HbA1c,5.3,%,Baseline panel
                2026-05-12,Omega-3 Index,6.2,%,Baseline panel
                2026-05-12,AM Cortisol,15.8,ug/dL,Baseline panel
                2026-10-20,ApoB,76,mg/dL,Follow-up panel
                2026-10-20,hs-CRP,0.4,mg/L,Follow-up panel
                2026-10-20,Ferritin,114,ng/mL,Follow-up panel
                2026-10-20,Vitamin D,64,ng/mL,Follow-up panel
                2026-10-20,Free Testosterone,156,pg/mL,Follow-up panel
                2026-10-20,HbA1c,5.0,%,Follow-up panel
                2026-10-20,Omega-3 Index,9.4,%,Follow-up panel
                2026-10-20,AM Cortisol,13.2,ug/dL,Follow-up panel
            """.trimIndent()
            BiomarkerVault.parseCsv(syntheticCsv).forEach(store::saveBiomarkerPanel)
        }

        if (store.recentDoses(1).isEmpty() && store.listSchedules().isEmpty()) {
            // Strictly synthetic demo PK fixtures: 6-week Tirzepatide SC titration + today caffeine + yesterday ethanol.
            val scheduleStartSec = today.minusDays(42).atTime(8, 0).atZone(zone).toEpochSecond()
            val demoScheduleId = "sched_demo_tirzepatide_01"
            store.upsertSchedule(
                DoseSchedule(
                    id = demoScheduleId,
                    compoundId = "tirzepatide_sc",
                    startEpochSec = scheduleStartSec,
                    active = true,
                    steps = listOf(
                        TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 28, "2.5 mg weekly"),
                        TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg weekly"),
                    ),
                    route = Route.SUBCUTANEOUS,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                ),
            )
            // 4 weekly doses at 2.5 mg (weeks 1-4) + 2 weekly doses at 5.0 mg (weeks 5-6)
            for (week in 0 until 6) {
                val doseMg = if (week < 4) 2.5 else 5.0
                val ts = today.minusDays((42 - week * 7).toLong()).atTime(8, 0).atZone(zone).toEpochSecond()
                store.logDose(
                    DoseEvent(
                        id = "demo_tirz_w${week + 1}",
                        compoundId = "tirzepatide_sc",
                        compoundName = "Tirzepatide (SC Weekly)",
                        doseMg = doseMg,
                        takenAtEpochSec = ts,
                        halfLifeHours = 120.0,
                        doseAmount = doseMg,
                        doseUnit = DoseUnit.MG,
                        route = Route.SUBCUTANEOUS,
                        formulation = Formulation.IMMEDIATE_RELEASE,
                        fedState = FedState.FASTED,
                        scheduleId = demoScheduleId,
                    ),
                )
            }
            // Today synthetic caffeine (08:30 120 mg + 13:30 80 mg)
            val caffeineAmAt = today.atTime(8, 30).atZone(zone).toEpochSecond()
            if (demoDoseHasHappened(caffeineAmAt)) store.logDose(
                DoseEvent(
                    id = "demo_caffeine_am",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 120.0,
                    takenAtEpochSec = caffeineAmAt,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = 120.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
            val caffeinePmAt = today.atTime(13, 30).atZone(zone).toEpochSecond()
            if (demoDoseHasHappened(caffeinePmAt)) store.logDose(
                DoseEvent(
                    id = "demo_caffeine_pm",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 80.0,
                    takenAtEpochSec = caffeinePmAt,
                    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
                    doseAmount = 80.0,
                    doseUnit = DoseUnit.MG,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.AUTO,
                ),
            )
            // Yesterday evening synthetic ethanol (1 US standard drink = 14 g)
            store.logDose(
                DoseEvent(
                    id = "demo_ethanol_prev",
                    compoundId = "ethanol",
                    compoundName = "Ethanol (Alcohol)",
                    doseMg = 14_000.0,
                    takenAtEpochSec = today.minusDays(1).atTime(19, 30).atZone(zone).toEpochSecond(),
                    halfLifeHours = 0.0,
                    doseAmount = 14.0,
                    doseUnit = DoseUnit.G,
                    route = Route.ORAL,
                    formulation = Formulation.IMMEDIATE_RELEASE,
                    fedState = FedState.FED,
                ),
            )
        }
    }
}
