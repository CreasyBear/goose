package com.noop.concierge

import android.content.Context
import com.noop.alarm.SmartAlarmScheduler
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.ConfounderType
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalProposal
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.Pharmacokinetics
import com.noop.ui.biohack.saveCheckInDose
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.core.CoreReaderState
import com.noop.core.CoreRestMode
import com.noop.core.CoreUserInputs
import com.noop.core.StrictJsonObject
import com.noop.data.JournalEntry
import com.noop.data.MoodStore
import com.noop.data.WhoopRepository
import com.noop.ingest.FoodHealthConnect
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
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
 * 1. Zero `com.noop.ui.*` imports in non-UI `com.noop.concierge`.
 * 2. Production writes route strictly to `CoreFood`, `CoreUserInputs`, `BiohackStore`, `MoodStore`,
 *    `SmartAlarmStore`/`SmartAlarmScheduler`, `CoreRestMode` + `noop.restMode.window.v1`, and
 *    `NoopPrefs.KEY_TRAVEL_MODE` on [Dispatchers.IO].
 * 3. Offline JVM tests can assert exact write counts (`writesBeforeConfirm == 0`, post-confirm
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
        plannedBedtimeSec: Long,
        proposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        provenanceTag: String,
    ): Int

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
    private val zoneProvider: () -> ZoneId = { ZoneId.systemDefault() },
) {
    /**
     * Commit a single user-confirmed [ConciergeActionCard].
     *
     * Refuses any card where `card.confirmed == false` without touching any store.
     */
    suspend fun commit(
        card: ConciergeActionCard,
        plannedBedtimeSec: Long? = null,
    ): ConciergeCommitResult {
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

        return withContext(Dispatchers.IO) {
            try {
                when (card) {
                    is ConciergeActionCard.MealCard -> commitMeal(card)
                    is ConciergeActionCard.CheckInCard -> commitCheckIn(card, plannedBedtimeSec)
                    is ConciergeActionCard.CommandCard -> commitCommand(card)
                    is ConciergeActionCard.BiometricAnswerCard -> ConciergeCommitResult.ReadOnly(card.cardId)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                ConciergeCommitResult.Failed(
                    cardId = card.cardId,
                    message = e.message?.takeIf { it.isNotBlank() } ?: "Unable to commit action.",
                )
            }
        }
    }

    private suspend fun commitMeal(card: ConciergeActionCard.MealCard): ConciergeCommitResult {
        if (card.items.isEmpty()) {
            return ConciergeCommitResult.Failed(card.cardId, "No meal items to log.")
        }

        val catalogLines = mutableListOf<ConciergeCartWriteLine>()
        val quickItems = mutableListOf<MealCardItem>()
        for (item in card.items) {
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
            } else {
                quickItems.add(item)
            }
        }

        var written = 0
        if (catalogLines.isNotEmpty()) {
            val fallbackOrigin = catalogLines.map { it.origin }.distinct().singleOrNull()
                ?: defaultOriginForProvenance(card.provenance)
            written += sink.logFoodCart(
                lines = catalogLines,
                atEpochSec = card.loggedAtEpochSec,
                mealSlot = card.mealSlot,
                fallbackOrigin = fallbackOrigin,
                photoId = card.localPhotoId,
            )
        }
        for (item in quickItems) {
            written += sink.logFoodQuick(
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
        }

        if (written <= 0) {
            return ConciergeCommitResult.Failed(card.cardId, "Unable to save meal.")
        }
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
        plannedBedtimeSec: Long?,
    ): ConciergeCommitResult {
        val zone = zoneProvider()
        val bedtimeSec = plannedBedtimeSec ?: run {
            val date = try {
                LocalDate.parse(card.dayKey)
            } catch (_: Exception) {
                LocalDate.now(zone)
            }
            date.atTime(23, 0).atZone(zone).toEpochSecond()
        }

        var written = sink.saveCheckIn(
            dayKey = card.dayKey,
            plannedBedtimeSec = bedtimeSec,
            proposals = card.draft.journalProposals,
            caffeineDoses = card.draft.caffeineDoses,
            mealTiming = card.draft.mealTiming,
            dailyNoteText = card.rawInput,
            saveDailyNote = card.saveDailyNote,
            provenanceTag = card.provenance.wireTag,
        )

        card.moodScore?.let { score ->
            sink.setMood(card.dayKey, score)
            written += 1
        }

        sink.noteDataChanged()
        return ConciergeCommitResult.Committed(
            cardId = card.cardId,
            writtenCount = written,
            summary = "Saved check-in ($written ${if (written == 1) "entry" else "entries"})",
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
        const val JOURNAL_DEVICE_ID = "noop-journal"
        const val DAILY_NOTE_CANONICAL = "Daily note"
        const val REST_MODE_PREF_KEY = "noop.restMode.window.v1"

        fun android(
            context: Context,
            repo: WhoopRepository,
            clock: () -> Long = { System.currentTimeMillis() },
        ): ConciergeCardExecutor = ConciergeCardExecutor(
            sink = AndroidConciergeCommitSink(
                context = context.applicationContext ?: context,
                repo = repo,
                clock = clock,
            ),
        )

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
    zone: ZoneId = ZoneId.systemDefault(),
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
 * Production Android [ConciergeCommitSink] talking strictly to non-UI stores on [Dispatchers.IO].
 * Zero `com.noop.ui.*` imports and zero writes to `NoopPrefs.KEY_STRAP_SETTING_WRITES`.
 */
class AndroidConciergeCommitSink(
    private val context: Context,
    private val repo: WhoopRepository,
    private val clock: () -> Long = { System.currentTimeMillis() },
) : ConciergeCommitSink {

    private val metabolicMutex = Mutex()
    private val moodStore = MoodStore(repo)

    override suspend fun logFoodCart(
        lines: List<ConciergeCartWriteLine>,
        atEpochSec: Long,
        mealSlot: String?,
        fallbackOrigin: String,
        photoId: String?,
    ): Int = withContext(Dispatchers.IO) {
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
    ): Int = withContext(Dispatchers.IO) {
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
        plannedBedtimeSec: Long,
        proposals: List<JournalProposal>,
        caffeineDoses: List<CaffeineDoseProposal>,
        mealTiming: MealTimingProposal?,
        dailyNoteText: String?,
        saveDailyNote: Boolean,
        provenanceTag: String,
    ): Int = withContext(Dispatchers.IO) {
        CoreRead.open(context)
        val store = CoreUserInputs(context)
        val rows = buildList {
            for (proposal in proposals) {
                add(
                    JournalEntry(
                        deviceId = ConciergeCardExecutor.JOURNAL_DEVICE_ID,
                        day = dayKey,
                        question = proposal.canonical,
                        answeredYes = proposal.answeredYes,
                        notes = ConciergeCardExecutor.formatProvenanceNote(proposal.noteSnippet, provenanceTag),
                        numericValue = proposal.numericValue,
                    ),
                )
            }
            val cleanNote = dailyNoteText?.trim().orEmpty()
            if (saveDailyNote && cleanNote.isNotEmpty()) {
                add(
                    JournalEntry(
                        deviceId = ConciergeCardExecutor.JOURNAL_DEVICE_ID,
                        day = dayKey,
                        question = ConciergeCardExecutor.DAILY_NOTE_CANONICAL,
                        answeredYes = true,
                        notes = ConciergeCardExecutor.formatProvenanceNote(cleanNote, provenanceTag),
                    ),
                )
            }
        }
        if (rows.isNotEmpty()) {
            CoreUserInputs.withJournalWriteLock { scope ->
                scope.write(store, rows)
            }
        }
        var extraWrites = 0
        if (caffeineDoses.isNotEmpty() || mealTiming != null) {
            val biohackStore = BiohackStoreProvider.get(context)
            for ((idx, dose) in caffeineDoses.withIndex()) {
                biohackStore.saveCheckInDose(buildConciergeCaffeineDoseEvent(dayKey, idx, dose))
                extraWrites += 1
            }
            if (mealTiming != null) {
                metabolicMutex.withLock {
                    val current = biohackStore.metabolicLog(dayKey)
                        ?: MetabolicDayLog(date = dayKey, bedtimeEpochSec = plannedBedtimeSec)
                    val nextConfounders = if (mealTiming.countsAsConfounder) {
                        current.confounders + ConfounderType.LATE_MEAL
                    } else {
                        current.confounders - ConfounderType.LATE_MEAL
                    }
                    biohackStore.saveMetabolicLog(
                        current.copy(
                            lastMealEpochSec = mealTiming.inferredEpochSec,
                            confounders = nextConfounders,
                        ),
                    )
                }
                extraWrites += 1
            }
        }
        rows.size + extraWrites
    }

    override suspend fun setMood(dayKey: String, score: Double) = withContext(Dispatchers.IO) {
        moodStore.setMood(dayKey, score)
    }

    override suspend fun applyPhoneAlarm(command: ConciergeCommand.SetPhoneAlarm): ConciergePhoneAlarmWriteResult =
        withContext(Dispatchers.IO) {
            // Strictly Phone Smart Alarm — NEVER modifies NoopPrefs.KEY_STRAP_SETTING_WRITES.
            val alarmStore = SmartAlarmStore.from(context)
            command.targetMinutes?.let { alarmStore.targetMinutes = it }
            command.windowMinutes?.let { alarmStore.windowMinutes = it }
            command.weekdays?.let { alarmStore.weekdays = it }
            alarmStore.enabled = command.enabled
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
                val label = String.format(java.util.Locale.US, "%02d:%02d", target / 60, target % 60)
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
        withContext(Dispatchers.IO) {
            syncRestModeWindow(
                enabled = command.enabled,
                durationDays = command.durationDays,
            )
        }

    override suspend fun applyTravelMode(command: ConciergeCommand.SetTravelMode): Boolean =
        withContext(Dispatchers.IO) {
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
                        originZoneId = ZoneId.systemDefault().id,
                    ),
                )
            } else {
                NoopPrefs.setTravelMode(context, null)
            }
            true
        }

    override suspend fun removeQueuedPhoto(jobId: String) = withContext(Dispatchers.IO) {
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
        val zone = ZoneId.systemDefault()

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
