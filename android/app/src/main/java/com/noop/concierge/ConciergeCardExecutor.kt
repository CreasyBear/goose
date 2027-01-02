package com.noop.concierge

import android.content.Context
import com.noop.NoopApplication
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalProposal
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.Pharmacokinetics
import com.noop.biohack.journalNotWrittenWords
import com.noop.biohack.saidWhy
import com.noop.core.CoreBiohackException
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreRestMode
import com.noop.core.CoreUserInputs
import com.noop.core.StrictJsonObject
import com.noop.data.MoodStore
import com.noop.data.ToolsAndMoreStore
import com.noop.data.WhoopRepository
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.CheckInStored
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Single Commit Gate result for [ConciergeCardExecutor.commit].
 *
 * Hard safety invariant:
 * - Unconfirmed cards (`card.confirmed == false`) are NEVER written ([RejectedUnconfirmed]).
 * - [ConciergeActionCard.BiometricAnswerCard] is strictly read-only ([ReadOnly], 0 writes).
 */
sealed interface ConciergeCommitResult {
    data class Committed(
        val cardId: String,
        val writtenCount: Int,
        val summary: String,
        val requiresExactAlarmPermission: Boolean = false,
    ) : ConciergeCommitResult

    data class RejectedUnconfirmed(val cardId: String) : ConciergeCommitResult
    data class ReadOnly(val cardId: String) : ConciergeCommitResult
    data class Failed(val cardId: String, val message: String) : ConciergeCommitResult
}

/** One catalog-backed cart line handed to [ConciergeCommitSink.logFoodCart]. */
data class ConciergeCartWriteLine(
    val catalogJson: String,
    val grams: Double,
    val origin: String,
    val photoId: String? = null,
    val portionLabel: String? = null,
)

/** Result returned by [ConciergeCommitSink.applyPhoneAlarm]. */
data class ConciergePhoneAlarmWriteResult(
    val applied: Boolean,
    val exactAlarmPermissionRequired: Boolean = false,
    val summary: String,
)

/**
 * Writable persistence port injected into [ConciergeCardExecutor].
 *
 * Keeping the write seam behind this interface guarantees:
 * 1. Production writes route strictly to `CoreFood`, `CoreUserInputs`, `BiohackStore`, `MoodStore`,
 *    `SmartAlarmStore`/`SmartAlarmScheduler`, `CoreRestMode` + `noop.restMode.window.v1`, and
 *    `NoopPrefs.KEY_TRAVEL_MODE` on [Dispatchers.IO].
 * 2. Offline JVM tests can assert exact write counts (`writesBeforeConfirm == 0`, post-confirm
 *    provenance & safety invariants) without requiring native JNI libraries.
 */
interface ConciergeCommitSink {
    suspend fun logFoodCart(
        lines: List<ConciergeCartWriteLine>,
        atEpochSec: Long,
        mealSlot: String?,
        fallbackOrigin: String,
        photoId: String?,
    ): Int

    suspend fun logFoodQuick(
        name: String,
        kcal: Double,
        proteinG: Double?,
        carbsG: Double?,
        fatG: Double?,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
        photoId: String?,
    ): Int

    suspend fun saveCheckIn(
        dayKey: String,
        proposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        provenanceTag: String,
        /** Made with the card: the same card confirmed twice is one save of its doses. */
        formId: String,
    ): CheckInStored

    suspend fun setMood(dayKey: String, score: Double)

    suspend fun applyPhoneAlarm(command: ConciergeCommand.SetPhoneAlarm): ConciergePhoneAlarmWriteResult

    suspend fun applyRestMode(command: ConciergeCommand.SetRestMode): Boolean

    suspend fun applyTravelMode(command: ConciergeCommand.SetTravelMode): Boolean

    suspend fun removeQueuedPhoto(jobId: String)

    fun noteDataChanged()
}

/**
 * Single Commit Gate for all [ConciergeActionCard] subtypes.
 *
 * Enforces:
 * - Zero silent unconfirmed DB writes (`card.confirmed` MUST be `true`).
 * - Exact provenance preservation (`barcode`/`label`/`voice`/`photo`/`coach`/`quick`/`search`).
 * - Phone Smart Alarm only — NEVER modifies `NoopPrefs.KEY_STRAP_SETTING_WRITES`.
 * - All disk/SQLite/JNI writes execute strictly on [Dispatchers.IO].
 */
class ConciergeCardExecutor(
    private val sink: ConciergeCommitSink,
    private val zoneProvider: () -> ZoneId = { com.noop.domain.GooseSessionClocks.current().zone },
    private val sampleModeBlocked: () -> Boolean = { false },
) {
    /**
     * Commit a single user-confirmed [ConciergeActionCard].
     *
     * Refuses any card where `card.confirmed == false` without touching any store.
     */
    suspend fun commit(
        card: ConciergeActionCard,
    ): ConciergeCommitResult {
        if (sampleModeBlocked()) {
            return ConciergeCommitResult.Failed(
                cardId = card.cardId,
                message = "Concierge actions are disabled in Sample Mode.",
            )
        }
        if (card is ConciergeActionCard.BiometricAnswerCard) {
            return ConciergeCommitResult.ReadOnly(card.cardId)
        }
        if (!card.confirmed) {
            return ConciergeCommitResult.RejectedUnconfirmed(card.cardId)
        }
        val validation = ConciergeCardValidator.validate(card)
        if (!validation.valid) {
            return ConciergeCommitResult.Failed(
                cardId = card.cardId,
                message = validation.errors.firstOrNull() ?: "Card validation failed.",
            )
        }

        return withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            try {
                when (card) {
                    is ConciergeActionCard.MealCard -> commitMeal(card)
                    is ConciergeActionCard.CheckInCard -> commitCheckIn(card)
                    is ConciergeActionCard.CommandCard -> commitCommand(card)
                    is ConciergeActionCard.BiometricAnswerCard -> ConciergeCommitResult.ReadOnly(card.cardId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ConciergeCommitResult.Failed(
                    cardId = card.cardId,
                    message = if (e is CoreBiohackException) journalNotWrittenWords(e) else saidWhy(e) ?: "Unable to commit action.",
                )
            }
        }
    }

    /** The items of a meal card that are saved while others of it are not. The food log has no save that takes them all together. */
    private val savedItems = HashMap<String, List<MealCardItem>>()

    /** Saves the items that no earlier try of this card saved. The card is done when every one of them is, so none counts twice. */
    private suspend fun commitMeal(card: ConciergeActionCard.MealCard): ConciergeCommitResult {
        if (card.items.isEmpty()) {
            return ConciergeCommitResult.Failed(card.cardId, "No meal items to log.")
        }
        val open = card.items.toMutableList()
        savedItems[card.cardId].orEmpty().forEach { open.remove(it) }
        var nowSaved = 0
        fun saved(items: List<MealCardItem>) {
            nowSaved += items.size
            savedItems[card.cardId] = savedItems[card.cardId].orEmpty() + items
        }

        val catalogLines = mutableListOf<ConciergeCartWriteLine>()
        val catalogItems = mutableListOf<MealCardItem>()
        val quickItems = mutableListOf<MealCardItem>()
        for (item in open) {
            val rawJson = item.catalogJson?.takeIf { it.isNotBlank() }
            val grams = item.grams?.takeIf { it.isFinite() && it > 0.0 }
            if (item.foodId != null && rawJson != null && grams != null) {
                catalogLines.add(
                    ConciergeCartWriteLine(
                        catalogJson = rawJson,
                        grams = grams,
                        origin = normalizeFoodOrigin(item.origin, card.provenance),
                        photoId = card.localPhotoId,
                    ),
                )
                catalogItems.add(item)
            } else {
                quickItems.add(item)
            }
        }

        if (catalogLines.isNotEmpty()) {
            val fallbackOrigin = catalogLines.map { it.origin }.distinct().singleOrNull()
                ?: defaultOriginForProvenance(card.provenance)
            val stored = sink.logFoodCart(
                lines = catalogLines,
                atEpochSec = card.loggedAtEpochSec,
                mealSlot = card.mealSlot,
                fallbackOrigin = fallbackOrigin,
                photoId = card.localPhotoId,
            )
            if (stored > 0) saved(catalogItems)
        }
        for (item in quickItems) {
            val stored = sink.logFoodQuick(
                name = item.name,
                kcal = item.kcal,
                proteinG = item.proteinG,
                carbsG = item.carbsG,
                fatG = item.fatG,
                atEpochSec = card.loggedAtEpochSec,
                mealSlot = card.mealSlot,
                origin = normalizeFoodOrigin(item.origin, card.provenance),
                photoId = card.localPhotoId,
            )
            if (stored > 0) saved(listOf(item))
        }

        val left = open.size - nowSaved
        if (left > 0) {
            if (nowSaved == 0) return ConciergeCommitResult.Failed(card.cardId, "Unable to save meal.")
            sink.noteDataChanged()
            return ConciergeCommitResult.Failed(card.cardId, "$left of ${open.size} items were not saved. Save again for the rest.")
        }
        val written = savedItems.remove(card.cardId).orEmpty().size
        card.localPhotoId?.takeIf { it.isNotBlank() }?.let { sink.removeQueuedPhoto(it) }
        sink.noteDataChanged()
        return ConciergeCommitResult.Committed(
            cardId = card.cardId,
            writtenCount = written,
            summary = "Logged $written meal ${if (written == 1) "item" else "items"}",
        )
    }

    private suspend fun commitCheckIn(
        card: ConciergeActionCard.CheckInCard,
    ): ConciergeCommitResult {
        val zone = zoneProvider()
        val saved = sink.saveCheckIn(
            dayKey = card.dayKey,
            proposals = card.draft.journalProposals,
            caffeineDoses = card.draft.caffeineDoses,
            mealTiming = card.draft.mealTiming,
            dailyNoteText = card.rawInput,
            saveDailyNote = card.saveDailyNote,
            provenanceTag = card.provenance.wireTag,
            formId = "concierge_${card.cardId}",
        )
        var written = saved.written

        card.moodScore?.let { score ->
            sink.setMood(card.dayKey, score)
            written += 1
        }

        sink.noteDataChanged()
        val keptNotice = ToolsAndMoreStore.notice(saved, zone)
        return ConciergeCommitResult.Committed(
            cardId = card.cardId,
            writtenCount = written,
            summary = listOfNotNull(
                "Saved check-in ($written ${if (written == 1) "entry" else "entries"})",
                keptNotice,
            ).joinToString(". "),
        )
    }

    private suspend fun commitCommand(card: ConciergeActionCard.CommandCard): ConciergeCommitResult {
        return when (val cmd = card.command) {
            is ConciergeCommand.SetPhoneAlarm -> {
                val res = sink.applyPhoneAlarm(cmd)
                if (!res.applied) {
                    ConciergeCommitResult.Failed(card.cardId, res.summary)
                } else {
                    sink.noteDataChanged()
                    ConciergeCommitResult.Committed(
                        cardId = card.cardId,
                        writtenCount = 1,
                        summary = res.summary,
                        requiresExactAlarmPermission = res.exactAlarmPermissionRequired,
                    )
                }
            }
            is ConciergeCommand.SetRestMode -> {
                val ok = sink.applyRestMode(cmd)
                if (!ok) {
                    ConciergeCommitResult.Failed(card.cardId, "Unable to update Rest Mode.")
                } else {
                    sink.noteDataChanged()
                    ConciergeCommitResult.Committed(
                        cardId = card.cardId,
                        writtenCount = 1,
                        summary = if (cmd.enabled) "Rest Mode enabled" else "Rest Mode turned off",
                    )
                }
            }
            is ConciergeCommand.SetTravelMode -> {
                val ok = sink.applyTravelMode(cmd)
                if (!ok) {
                    ConciergeCommitResult.Failed(card.cardId, "Unable to update Travel Mode.")
                } else {
                    sink.noteDataChanged()
                    ConciergeCommitResult.Committed(
                        cardId = card.cardId,
                        writtenCount = 1,
                        summary = if (cmd.enabled) "Travel Mode enabled" else "Travel Mode turned off",
                    )
                }
            }
        }
    }

    companion object {
        const val REST_MODE_PREF_KEY = "noop.restMode.window.v1"

        fun android(
            context: Context,
            repo: WhoopRepository,
            clock: () -> Long = { com.noop.domain.GooseSessionClocks.current().nowMs() },
        ): ConciergeCardExecutor {
            val appContext = context.applicationContext ?: context
            return ConciergeCardExecutor(
                sink = AndroidConciergeCommitSink(
                    context = appContext,
                    repo = repo,
                    clock = clock,
                ),
                sampleModeBlocked = { NoopApplication.writerAdmissionOrNull(appContext)?.isSampleMode == true },
            )
        }

        internal fun normalizeFoodOrigin(rawOrigin: String, provenance: ConciergeProvenance): String {
            val cleaned = rawOrigin.trim().lowercase()
            return if (cleaned in ConciergeCardValidator.ALLOWED_FOOD_ORIGINS) {
                cleaned
            } else {
                defaultOriginForProvenance(provenance)
            }
        }

        internal fun defaultOriginForProvenance(provenance: ConciergeProvenance): String = when (provenance) {
            ConciergeProvenance.BARCODE -> "barcode"
            ConciergeProvenance.OCR -> "label"
            ConciergeProvenance.VOICE_PARSED -> "voice"
            ConciergeProvenance.PHOTO_ESTIMATED -> "photo"
            ConciergeProvenance.COACH_REFINED -> "coach"
            ConciergeProvenance.TEXT_PARSED -> "search"
            ConciergeProvenance.MEASURED -> "search"
        }

        internal fun formatProvenanceNote(snippet: String?, provenanceTag: String): String {
            val clean = snippet?.trim().orEmpty()
            val suffix = "[$provenanceTag]"
            return when {
                clean.isEmpty() -> suffix
                clean.contains(suffix, ignoreCase = true) -> clean
                else -> "$clean $suffix"
            }
        }
    }
}

internal fun buildConciergeCaffeineDoseEvent(
    dayKey: String,
    index: Int,
    dose: CaffeineDoseProposal,
    zone: ZoneId = com.noop.domain.GooseSessionClocks.current().zone,
): DoseEvent = DoseEvent(
    id = "concierge_caf_${dayKey}_${dose.inferredEpochSec}_$index",
    compoundId = Pharmacokinetics.CAFFEINE.id,
    compoundName = dose.label,
    doseMg = dose.totalMg,
    takenAtEpochSec = dose.inferredEpochSec,
    halfLifeHours = Pharmacokinetics.CAFFEINE_HALF_LIFE_HOURS,
    utcOffsetSeconds = com.noop.biohack.captureOffsetSeconds(dose.inferredEpochSec, zone),
)

/**
 * Production Android [ConciergeCommitSink], on [Dispatchers.IO]. Zero writes to `NoopPrefs.KEY_STRAP_SETTING_WRITES`.
 */
class AndroidConciergeCommitSink(
    private val context: Context,
    private val repo: WhoopRepository,
    private val clock: () -> Long = { com.noop.domain.GooseSessionClocks.current().nowMs() },
) : ConciergeCommitSink {

    private val metabolicMutex = Mutex()
    private val moodStore = MoodStore(repo)

    override suspend fun logFoodCart(
        lines: List<ConciergeCartWriteLine>,
        atEpochSec: Long,
        mealSlot: String?,
        fallbackOrigin: String,
        photoId: String?,
    ): Int = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        CoreRead.open(context)
        val cartLines = lines.mapNotNull { line ->
            val obj = try {
                JSONObject(line.catalogJson)
            } catch (_: Exception) {
                null
            } ?: return@mapNotNull null
            CoreFood.CartLine(
                item = CoreFood.item(obj),
                grams = line.grams,
                portionLabel = line.portionLabel,
                origin = line.origin,
                photoId = line.photoId,
            )
        }
        if (cartLines.isEmpty()) return@withContext 0
        val entries = CoreFood.logCart(
            lines = cartLines,
            atEpoch = atEpochSec,
            meal = mealSlot,
            origin = fallbackOrigin,
            photoId = photoId,
        )
        if (entries.isNotEmpty()) {
            FoodHealthConnect.wrote(context, entries)
        }
        entries.size
    }

    override suspend fun logFoodQuick(
        name: String,
        kcal: Double,
        proteinG: Double?,
        carbsG: Double?,
        fatG: Double?,
        atEpochSec: Long,
        mealSlot: String?,
        origin: String,
        photoId: String?,
    ): Int = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        CoreRead.open(context)
        val entries = CoreFood.quick(
            name = name,
            kcal = kcal,
            protein = proteinG,
            carbs = carbsG,
            fat = fatG,
            atEpoch = atEpochSec,
            meal = mealSlot,
            origin = origin,
            photoId = photoId,
        )
        if (entries.isNotEmpty()) {
            FoodHealthConnect.wrote(context, entries)
        }
        entries.size
    }

    override suspend fun saveCheckIn(
        dayKey: String,
        proposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        provenanceTag: String,
        formId: String,
    ): CheckInStored = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        CoreRead.open(context)
        val zone = com.noop.domain.GooseSessionClocks.current().zone
        ToolsAndMoreStore.storeCheckIn(
            context, CoreUserInputs(context), dayKey,
            rows = ToolsAndMoreStore.checkInRows(dayKey, proposals, dailyNoteText.takeIf { saveDailyNote }) {
                ConciergeCardExecutor.formatProvenanceNote(it, provenanceTag)
            },
            caffeine = caffeineDoses.mapIndexed { idx, dose -> buildConciergeCaffeineDoseEvent(dayKey, idx, dose, zone) },
            mealTiming = mealTiming, metabolicMutex = metabolicMutex, formId = formId, zone = zone,
        )
    }

    override suspend fun setMood(dayKey: String, score: Double) = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        moodStore.setMood(dayKey, score)
    }

    override suspend fun applyPhoneAlarm(command: ConciergeCommand.SetPhoneAlarm): ConciergePhoneAlarmWriteResult =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            // Strictly Phone Smart Alarm — NEVER modifies NoopPrefs.KEY_STRAP_SETTING_WRITES.
            val alarmStore = SmartAlarmStore.from(context)
            command.targetMinutes?.let { alarmStore.targetMinutes = it }
            command.windowMinutes?.let { alarmStore.windowMinutes = it }
            command.weekdays?.let { alarmStore.weekdays = it }
            alarmStore.enabled = command.enabled
            // The user confirmed this card, so the strap follows it as it follows the switch in the planner.
            (context.applicationContext as? com.noop.NoopApplication)?.ble?.phoneAlarmTapped()
            if (!command.enabled) {
                SmartAlarmScheduler.cancel(context, alarmStore)
                ConciergePhoneAlarmWriteResult(
                    applied = true,
                    exactAlarmPermissionRequired = false,
                    summary = "Phone Smart Alarm turned off",
                )
            } else {
                val canExact = SmartAlarmScheduler.canScheduleExact(context)
                val armed = if (canExact) SmartAlarmScheduler.arm(context, alarmStore) != null else false
                val target = alarmStore.targetMinutes
                val label = com.noop.domain.GooseClockText.of(target / 60, target % 60)
                ConciergePhoneAlarmWriteResult(
                    applied = true,
                    exactAlarmPermissionRequired = !canExact || !armed,
                    summary = if (armed) {
                        "Phone Smart Alarm set for $label"
                    } else {
                        "Phone Smart Alarm saved ($label) — allow exact alarms to arm"
                    },
                )
            }
        }

    override suspend fun applyRestMode(command: ConciergeCommand.SetRestMode): Boolean =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            syncRestModeWindow(
                enabled = command.enabled,
                durationDays = command.durationDays,
            )
        }

    override suspend fun applyTravelMode(command: ConciergeCommand.SetTravelMode): Boolean =
        withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
            val nowMs = clock()
            if (command.freezeBaseline) {
                val restOk = syncRestModeWindow(enabled = command.enabled, durationDays = null)
                if (!restOk) return@withContext false
            }
            if (command.enabled) {
                NoopPrefs.setTravelMode(
                    context,
                    NoopPrefs.TravelModeState(
                        activatedAtEpochMs = nowMs,
                        expiresAtEpochMs = null,
                        originZoneId = com.noop.domain.GooseSessionClocks.current().zone.id,
                    ),
                )
            } else {
                NoopPrefs.setTravelMode(context, null)
            }
            true
        }

    override suspend fun removeQueuedPhoto(jobId: String) = withContext(Dispatchers.IO + com.noop.domain.GooseSessionClocks.element()) {
        ConciergeCaptureQueue.forContext(context, clock).remove(jobId)
        Unit
    }

    override fun noteDataChanged() {
        CoreReaderState.noteDataChanged()
    }

    private fun syncRestModeWindow(enabled: Boolean, durationDays: Int?): Boolean {
        CoreRead.open(context)
        val prefs = NoopPrefs.of(context)
        val nowMs = clock()
        val expiresMs = if (enabled && durationDays != null && durationDays > 0) {
            nowMs + durationDays.toLong() * 24L * 60L * 60L * 1_000L
        } else {
            null
        }
        val zone = com.noop.domain.GooseSessionClocks.current().zone

        return CoreReaderState.withReaderScope { snapshot ->
            val owner = snapshot.scope.activeDeviceId
            val ownerToken = owner.takeIf { it.isNotBlank() }?.let(::sha256Hex)
            val coreUp = CoreReaderState.coreAvailable

            if (coreUp) {
                if (ownerToken == null) return@withReaderScope false
                val wire = if (enabled) {
                    val startDay = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate().toString()
                    JSONObject()
                        .put("version", 1)
                        .put("deviceToken", ownerToken)
                        .put("startDay", startDay)
                        .put("activatedAtEpochMs", nowMs)
                        .apply {
                            if (expiresMs != null) {
                                val endDay = Instant.ofEpochMilli(expiresMs - 1L).atZone(zone).toLocalDate().toString()
                                put("endDay", maxOf(startDay, endDay))
                                put("expiresAtEpochMs", expiresMs)
                            }
                        }
                } else {
                    JSONObject().put("deviceToken", ownerToken)
                }
                val resp = CoreRestMode.dispatch(if (enabled) "restMode.sync" else "restMode.close", wire)
                val syncedNative = resp != null && StrictJsonObject.parse(resp)?.opt("ok") == true
                if (!syncedNative) {
                    // Never mutate local REST_MODE_PREF_KEY when native core sync failed.
                    return@withReaderScope false
                }
            }

            val edit = prefs.edit()
            if (!enabled) {
                edit.remove(ConciergeCardExecutor.REST_MODE_PREF_KEY)
            } else {
                val payload = JSONObject()
                    .put("version", 1)
                    .put("activatedAtEpochMs", nowMs)
                    .apply {
                        if (expiresMs != null) put("expiresAtEpochMs", expiresMs)
                        if (ownerToken != null) put("deviceToken", ownerToken)
                    }
                edit.putString(ConciergeCardExecutor.REST_MODE_PREF_KEY, payload.toString())
            }
            edit.apply()
            true
        }
    }

    private fun sha256Hex(value: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
}
