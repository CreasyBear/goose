package com.noop.ui.capture

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClocks
import com.noop.readmodel.CoreFoodComboSuggestionView
import com.noop.readmodel.CoreFoodEntryView
import com.noop.readmodel.CoreFoodHabitView
import com.noop.readmodel.CoreFoodItemView
import com.noop.readmodel.CoreFoodMealView

import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.calendarDateForLogicalDay
import com.noop.biohack.captureInstantSec
import com.noop.biohack.captureWindowSec
import com.noop.biohack.civilInterval
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.resolveActiveDayUndoReceipt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** Host entry modes for unified Food capture (`w5-cross-lane-contracts.md` §7, `DC-P3FBW-055`). */
enum class FoodCaptureEntryMode {
    Main,
    Search,
    Barcode,
    LabelOcr,
    QuickMacro,
    Voice,
    CoachPhoto,
    ;

    fun provenanceOrigin(
        voiceQueryActive: Boolean = false,
        isOnlineHit: Boolean = false,
        hasPhotoAttachment: Boolean = this == CoachPhoto,
    ): String = when (this) {
        Barcode -> "barcode"
        LabelOcr -> "label"
        QuickMacro -> if (voiceQueryActive) "voice" else "quick"
        Voice -> "voice"
        CoachPhoto -> if (hasPhotoAttachment) "photo" else "coach"
        Main, Search -> when {
            isOnlineHit -> "online"
            voiceQueryActive -> "voice"
            else -> "search"
        }
    }
}

/** Saved-state-friendly Food capture launch descriptor (`w5-cross-lane-contracts.md` §7, `DC-P3FBW-031`). */
data class FoodCaptureLaunch(
    val mode: FoodCaptureEntryMode = FoodCaptureEntryMode.Main,
    val mealSlot: String? = null,
    val atEpochSec: Long? = null,
    val autoStartVoice: Boolean = false,
) {
    companion object {
        val Saver: Saver<FoodCaptureLaunch, String> = Saver(
            save = { req ->
                JSONObject().apply {
                    put("mode", req.mode.name)
                    req.mealSlot?.let { put("mealSlot", it) }
                    req.atEpochSec?.let { put("atEpochSec", it) }
                    put("autoStartVoice", req.autoStartVoice)
                }.toString()
            },
            restore = { raw ->
                runCatching {
                    val o = JSONObject(raw)
                    val modeName = o.optString("mode", FoodCaptureEntryMode.Main.name)
                    FoodCaptureLaunch(
                        mode = FoodCaptureEntryMode.entries.firstOrNull { it.name == modeName } ?: FoodCaptureEntryMode.Main,
                        mealSlot = o.optString("mealSlot", "").ifEmpty { null },
                        atEpochSec = if (o.has("atEpochSec")) o.getLong("atEpochSec") else null,
                        autoStartVoice = o.optBoolean("autoStartVoice", false),
                    )
                }.getOrNull()
            },
        )
    }
}

internal enum class PostCommitOverlayDisposition {
    SHOW_UNDO,
    FINISH_IMMEDIATELY,
    SHOW_CAPTURE_OR_MENU,
}

internal fun resolvePostCommitOverlayDisposition(
    waitingUndoFinish: Boolean,
    pendingReceipt: UndoableCommitReceipt?,
    activeDayKey: String,
    nowEpochMs: Long = GooseSessionClocks.current().nowMs(),
    delegatesReceiptToCaller: Boolean = false,
    undoInFlight: Boolean = false,
    reopenNonce: Int = 0,
    lastHandledReopenNonce: Int = 0,
): Pair<PostCommitOverlayDisposition, UndoableCommitReceipt?> {
    if (delegatesReceiptToCaller || reopenNonce > lastHandledReopenNonce || !waitingUndoFinish) {
        return PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU to null
    }
    val activeReceipt = resolveActiveDayUndoReceipt(pendingReceipt, activeDayKey)
        ?.takeIf { undoInFlight || it.recoveryMessage != null || it.isUndoWindowOpen(nowEpochMs) }
    if (activeReceipt != null) {
        return PostCommitOverlayDisposition.SHOW_UNDO to activeReceipt
    }
    return PostCommitOverlayDisposition.FINISH_IMMEDIATELY to null
}

internal abstract class TransientUndoReceiptViewModel : ViewModel() {
    var pendingReceipt by mutableStateOf<UndoableCommitReceipt?>(null)
        private set

    var undoInFlight by mutableStateOf(false)
        private set

    private var expiryJob: Job? = null

    fun publishReceipt(
        receipt: UndoableCommitReceipt,
        expiryScope: CoroutineScope = viewModelScope,
        nowEpochMs: () -> Long = GooseSessionClocks.current()::nowMs,
    ) {
        expiryJob?.cancel()
        undoInFlight = false
        pendingReceipt = receipt
        expiryJob = expiryScope.launch {
            val remainingMs = receipt.expiresAtMs - nowEpochMs()
            if (remainingMs > 0L) delay(remainingMs)
            if (!undoInFlight && receipt.recoveryMessage == null && pendingReceipt?.receiptId == receipt.receiptId) {
                pendingReceipt = null
            }
        }
    }

    fun clearReceipt() {
        expiryJob?.cancel()
        expiryJob = null
        undoInFlight = false
        pendingReceipt = null
    }

    fun pruneIfOrphanedOrExpired(
        waitingUndoFinish: Boolean,
        delegatesReceiptToCaller: Boolean = false,
        nowEpochMs: Long = GooseSessionClocks.current().nowMs(),
    ): Boolean {
        val current = pendingReceipt ?: return false
        if (delegatesReceiptToCaller || !waitingUndoFinish || (!undoInFlight && current.recoveryMessage == null && !current.isUndoWindowOpen(nowEpochMs))) {
            clearReceipt()
            return true
        }
        return false
    }

    fun onDisposedFromComposition(isChangingConfigurations: Boolean) {
        if (!isChangingConfigurations && !undoInFlight) {
            clearReceipt()
        }
    }

    fun performUndo(
        receipt: UndoableCommitReceipt,
        undoScope: CoroutineScope = viewModelScope,
        nowEpochMs: Long = GooseSessionClocks.current().nowMs(),
        onDataMutated: () -> Unit = JournalStore::noteDataChanged,
    ) {
        if (undoInFlight || pendingReceipt?.receiptId != receipt.receiptId) return
        expiryJob?.cancel()
        expiryJob = null
        undoInFlight = true
        undoScope.launch {
            val result = receipt.undo(nowEpochMs = nowEpochMs)
            if (result is IntakeUndoResult.Undone) onDataMutated()
            if (pendingReceipt?.receiptId != receipt.receiptId) return@launch
            undoInFlight = false
            if (result !is IntakeUndoResult.Failed) clearReceipt()
        }
    }
}

internal class FoodCaptureUndoViewModel : TransientUndoReceiptViewModel()

internal object OptimisticFoodSwipeTracker {
    fun markSwipingOut(current: Set<String>, entryId: String): Set<String> = current + entryId
    fun reconcileWithLoadedEntries(swipingOutIds: Set<String>, loadedEntryIds: Set<String>): Set<String> = swipingOutIds.intersect(loadedEntryIds)
    fun restoreAfterFailure(swipingOutIds: Set<String>, entryId: String): Set<String> = swipingOutIds - entryId
}

/**
 * PR #327 explicit local-time states for DST-safe and past-day intake capture (`R1-02` / `M1 #18`).
 *
 * Only [Resolved] is saveable ([canSave == true]). [Unselected], [Gap] (nonexistent spring-forward
 * wall time), [Repeated] (ambiguous fall-back wall time requiring an explicit offset choice), and
 * [Stale] (time zone changed since selection) all refuse save until cleanly resolved.
 */
sealed interface CaptureTimeState {
    val canSave: Boolean get() = this is Resolved
    val resolvedInstant: Instant? get() = (this as? Resolved)?.instant
    val resolvedEpochSec: Long? get() = (this as? Resolved)?.instant?.epochSecond

    data class Unselected(
        val selectedDate: LocalDate,
        val zoneId: ZoneId,
    ) : CaptureTimeState

    data class Gap(
        val localDateTime: LocalDateTime,
        val zoneId: ZoneId,
        val gapStartInstant: Instant,
        val gapEndLocalTime: LocalTime,
        val offsetBefore: ZoneOffset,
        val offsetAfter: ZoneOffset,
    ) : CaptureTimeState

    data class Repeated(
        val localDateTime: LocalDateTime,
        val zoneId: ZoneId,
        val earlierOffset: ZoneOffset,
        val laterOffset: ZoneOffset,
        val earlierInstant: Instant,
        val laterInstant: Instant,
    ) : CaptureTimeState {
        /** Offset delta in seconds between the earlier and later valid offsets (e.g. 3,600s NY, 1,800s Lord Howe). */
        val offsetDifferenceSeconds: Int
            get() = earlierOffset.totalSeconds - laterOffset.totalSeconds

        /** Resolves this ambiguous time once the wearer explicitly picks one of its two valid offsets. */
        fun chooseOffset(offset: ZoneOffset): CaptureTimeState = when (offset) {
            earlierOffset -> Resolved(earlierInstant, zoneId, earlierOffset, localDateTime)
            laterOffset -> Resolved(laterInstant, zoneId, laterOffset, localDateTime)
            else -> this
        }
    }

    data class Resolved(
        val instant: Instant,
        val zoneId: ZoneId,
        val offset: ZoneOffset = zoneId.rules.getOffset(instant),
        val localDateTime: LocalDateTime = instant.atZone(zoneId).toLocalDateTime(),
    ) : CaptureTimeState

    data class Stale(
        val previousZoneId: ZoneId,
        val currentZoneId: ZoneId,
        val previousState: CaptureTimeState,
    ) : CaptureTimeState
}

internal fun resolveCaptureTimeState(
    selectedDate: LocalDate,
    localTime: LocalTime?,
    zoneId: ZoneId,
    logical: Boolean = false,
    chosenOffset: ZoneOffset? = null,
): CaptureTimeState {
    if (localTime == null) return CaptureTimeState.Unselected(selectedDate, zoneId)
    val calendarDate = calendarDateForLogicalDay(selectedDate, localTime, logical)
    val ldt = LocalDateTime.of(calendarDate, localTime)
    val rules = zoneId.rules
    val validOffsets = rules.getValidOffsets(ldt)
    return when (validOffsets.size) {
        0 -> {
            val transition = rules.getTransition(ldt)
            CaptureTimeState.Gap(
                localDateTime = ldt,
                zoneId = zoneId,
                gapStartInstant = transition.instant,
                gapEndLocalTime = transition.dateTimeAfter.toLocalTime(),
                offsetBefore = transition.offsetBefore,
                offsetAfter = transition.offsetAfter,
            )
        }
        2 -> {
            val earlierOffset = validOffsets[0]
            val laterOffset = validOffsets[1]
            val earlierInstant = ldt.toInstant(earlierOffset)
            val laterInstant = ldt.toInstant(laterOffset)
            when (chosenOffset) {
                earlierOffset -> CaptureTimeState.Resolved(earlierInstant, zoneId, earlierOffset, ldt)
                laterOffset -> CaptureTimeState.Resolved(laterInstant, zoneId, laterOffset, ldt)
                else -> CaptureTimeState.Repeated(
                    localDateTime = ldt,
                    zoneId = zoneId,
                    earlierOffset = earlierOffset,
                    laterOffset = laterOffset,
                    earlierInstant = earlierInstant,
                    laterInstant = laterInstant,
                )
            }
        }
        else -> {
            val offset = validOffsets[0]
            CaptureTimeState.Resolved(ldt.toInstant(offset), zoneId, offset, ldt)
        }
    }
}

internal fun parseCaptureTimeState(
    hmText: String,
    selectedDate: LocalDate,
    zoneId: ZoneId,
    logical: Boolean = false,
    chosenOffset: ZoneOffset? = null,
): CaptureTimeState {
    val parts = hmText.trim().split(':')
    if (parts.size != 2) return CaptureTimeState.Unselected(selectedDate, zoneId)
    val hour = parts[0].trim().toIntOrNull() ?: return CaptureTimeState.Unselected(selectedDate, zoneId)
    val minute = parts[1].trim().toIntOrNull() ?: return CaptureTimeState.Unselected(selectedDate, zoneId)
    if (hour !in 0..23 || minute !in 0..59) return CaptureTimeState.Unselected(selectedDate, zoneId)
    return resolveCaptureTimeState(selectedDate, LocalTime.of(hour, minute), zoneId, logical, chosenOffset)
}

internal fun reconcileCaptureTimeZone(
    state: CaptureTimeState,
    currentZoneId: ZoneId,
): CaptureTimeState = when (state) {
    is CaptureTimeState.Unselected ->
        if (state.zoneId == currentZoneId) state else CaptureTimeState.Unselected(state.selectedDate, currentZoneId)
    is CaptureTimeState.Gap ->
        if (state.zoneId == currentZoneId) state else CaptureTimeState.Stale(state.zoneId, currentZoneId, state)
    is CaptureTimeState.Repeated ->
        if (state.zoneId == currentZoneId) state else CaptureTimeState.Stale(state.zoneId, currentZoneId, state)
    is CaptureTimeState.Resolved ->
        if (state.zoneId == currentZoneId) state else CaptureTimeState.Stale(state.zoneId, currentZoneId, state)
    is CaptureTimeState.Stale ->
        if (state.currentZoneId == currentZoneId) state else CaptureTimeState.Stale(state.previousZoneId, currentZoneId, state.previousState)
}

/**
 * Final save-time gate: returns a commit epoch-second ONLY when [state] is [CaptureTimeState.Resolved]
 * in [currentZoneId]. Returns `null` (refuses save) for [CaptureTimeState.Unselected],
 * [CaptureTimeState.Gap], [CaptureTimeState.Repeated], and [CaptureTimeState.Stale].
 */
internal fun validateCaptureSaveEpochSec(
    state: CaptureTimeState,
    currentZoneId: ZoneId,
): Long? = (reconcileCaptureTimeZone(state, currentZoneId) as? CaptureTimeState.Resolved)?.instant?.epochSecond

internal fun formatWallHm24(epochSec: Long, zoneId: ZoneId): String {
    val lt = Instant.ofEpochSecond(epochSec).atZone(zoneId).toLocalTime()
    return com.noop.domain.GooseClockText.of(lt.hour, lt.minute)
}

internal fun parseFlexibleWallHm(text: String): Pair<Int, Int>? {
    val normalized = text.trim().replace('\u202F', ' ').replace('\u00A0', ' ').trim()
    if (normalized.isEmpty()) return null
    val upper = normalized.uppercase(Locale.US)
    val meridiem = when {
        upper.endsWith(" AM") || upper.endsWith("AM") -> "AM"
        upper.endsWith(" PM") || upper.endsWith("PM") -> "PM"
        else -> null
    }
    val clockPart = if (meridiem != null) {
        normalized.dropLast(meridiem.length).trim()
    } else {
        normalized
    }
    val parts = clockPart.split(':')
    if (parts.size != 2) return null
    val rawHour = parts[0].trim().toIntOrNull() ?: return null
    val minute = parts[1].trim().toIntOrNull() ?: return null
    if (minute !in 0..59) return null
    val hour24 = when (meridiem) {
        null -> if (rawHour in 0..23) rawHour else return null
        "AM" -> when (rawHour) {
            12 -> 0
            in 1..11 -> rawHour
            else -> return null
        }
        "PM" -> when (rawHour) {
            12 -> 12
            in 1..11 -> rawHour + 12
            else -> return null
        }
        else -> return null
    }
    return hour24 to minute
}

/**
 * Edit-safe wall-time resolver for logged food/dose editors (`4A`):
 * - If [sourceZoneId] differs from [zoneId], returns [CaptureTimeState.Stale] so an open editor
 *   NEVER silently commits a stale instant across a time zone change.
 * - If [hmText] matches [originalFormattedHm] unchanged (and no explicit [chosenOffset] override
 *   was supplied), verifies that [originalEpochSec] round-trips to the displayed wall clock time in
 *   [zoneId] before preserving [originalEpochSec] verbatim (so NY Nov 1 `01:30` at `06:30Z` or
 *   Lord Howe `01:45` never silently shifts earlier, AND mismatched display/epoch pairs are rejected).
 * - If the wearer changed [hmText], routes through explicit [parseCaptureTimeState] so DST [Gap]
 *   and unresolved [Repeated] times fail [validateCaptureSaveEpochSec] instead of silently shifting.
 */
internal fun resolveEditedWallTimeState(
    hmText: String,
    originalEpochSec: Long,
    originalFormattedHm: String,
    civilDate: LocalDate,
    zoneId: ZoneId,
    chosenOffset: ZoneOffset? = null,
    sourceZoneId: ZoneId = zoneId,
): CaptureTimeState {
    val trimmed = hmText.trim()
    val originalTrimmed = originalFormattedHm.trim()
    if (sourceZoneId != zoneId) {
        val prior = if (chosenOffset == null && originalTrimmed.isNotEmpty() && trimmed == originalTrimmed) {
            CaptureTimeState.Resolved(Instant.ofEpochSecond(originalEpochSec), sourceZoneId)
        } else {
            parseCaptureTimeState(trimmed, civilDate, sourceZoneId, logical = false, chosenOffset = chosenOffset)
        }
        return CaptureTimeState.Stale(
            previousZoneId = sourceZoneId,
            currentZoneId = zoneId,
            previousState = prior,
        )
    }
    if (chosenOffset == null && originalTrimmed.isNotEmpty() && trimmed == originalTrimmed) {
        val zdt = Instant.ofEpochSecond(originalEpochSec).atZone(zoneId)
        val parsed = parseFlexibleWallHm(trimmed)
        if (parsed != null && parsed.first == zdt.hour && parsed.second == zdt.minute) {
            return CaptureTimeState.Resolved(Instant.ofEpochSecond(originalEpochSec), zoneId)
        }
        // Display label and anchor epoch disagree in [zoneId]: never save a mismatched instant.
        return parseCaptureTimeState(trimmed, civilDate, zoneId, logical = false, chosenOffset = null)
    }
    return parseCaptureTimeState(trimmed, civilDate, zoneId, logical = false, chosenOffset = chosenOffset)
}

/**
 * Coupled wall-time editor state (`4A`): keeps `(sourceZoneId, anchorEpochSec, anchorFormattedHm,
 * hmText, currentEpochSec)` together so stepping `+15m` and then switching time zone can NEVER
 * display the pre-step original time while saving the post-step epoch.
 */
internal data class EditedWallTimeState(
    val sourceZoneId: ZoneId,
    val anchorEpochSec: Long,
    val anchorFormattedHm: String,
    val hmText: String,
    val currentEpochSec: Long = anchorEpochSec,
) {
    fun withSteppedEpoch(
        nextEpochSec: Long,
        zoneId: ZoneId,
        formatter: (Long, ZoneId) -> String = ::formatWallHm24,
    ): EditedWallTimeState {
        val formatted = formatter(nextEpochSec, zoneId)
        return EditedWallTimeState(
            sourceZoneId = zoneId,
            anchorEpochSec = nextEpochSec,
            anchorFormattedHm = formatted,
            hmText = formatted,
            currentEpochSec = nextEpochSec,
        )
    }

    fun withTypedText(
        raw: String,
        civilDate: LocalDate,
        zoneId: ZoneId,
    ): EditedWallTimeState {
        val clipped = raw.take(8)
        val aligned = if (sourceZoneId == zoneId) {
            this
        } else {
            copy(sourceZoneId = zoneId, anchorFormattedHm = "")
        }
        val candidate = aligned.copy(hmText = clipped)
        val resolved = candidate.resolveIn(civilDate, zoneId)
        val validEpoch = validateCaptureSaveEpochSec(resolved, zoneId)
        return candidate.copy(currentEpochSec = validEpoch ?: candidate.currentEpochSec)
    }

    /** Explicitly adopts [newZoneId] by reformatting the CURRENT edited [currentEpochSec] consistently. */
    fun reanchorToZone(
        newZoneId: ZoneId,
        formatter: (Long, ZoneId) -> String = ::formatWallHm24,
    ): EditedWallTimeState {
        val formatted = formatter(currentEpochSec, newZoneId)
        return EditedWallTimeState(
            sourceZoneId = newZoneId,
            anchorEpochSec = currentEpochSec,
            anchorFormattedHm = formatted,
            hmText = formatted,
            currentEpochSec = currentEpochSec,
        )
    }

    fun resolveIn(
        civilDate: LocalDate,
        currentZoneId: ZoneId,
        chosenOffset: ZoneOffset? = null,
    ): CaptureTimeState = resolveEditedWallTimeState(
        hmText = hmText,
        originalEpochSec = anchorEpochSec,
        originalFormattedHm = anchorFormattedHm,
        civilDate = civilDate,
        zoneId = currentZoneId,
        chosenOffset = chosenOffset,
        sourceZoneId = sourceZoneId,
    )

    companion object {
        fun initial(
            loggedAtEpochSec: Long,
            zoneId: ZoneId,
            formatter: (Long, ZoneId) -> String = ::formatWallHm24,
        ): EditedWallTimeState {
            val formatted = formatter(loggedAtEpochSec, zoneId)
            return EditedWallTimeState(
                sourceZoneId = zoneId,
                anchorEpochSec = loggedAtEpochSec,
                anchorFormattedHm = formatted,
                hmText = formatted,
                currentEpochSec = loggedAtEpochSec,
            )
        }
    }
}

/**
 * Edit-safe time-picker resolver (`4A`):
 * - When [editing] and the picked `(hour, minute)` matches the current wall time unchanged (with no
 *   explicit [chosenOffset]), preserves [currentEpochSec] verbatim (e.g. `06:30Z` on NY Nov 1).
 * - Otherwise resolves through [resolveCaptureTimeState] so DST [Gap] (`2026-03-08 02:30` NY,
 *   `2026-10-04 02:15` Lord Howe) and unresolved [Repeated] (`2026-11-01 01:30` NY, `2026-04-05 01:45`
 *   Lord Howe) remain unsaveable instead of silently normalizing.
 */
internal fun resolvePickedWallTimeState(
    currentEpochSec: Long,
    hour: Int,
    minute: Int,
    zoneId: ZoneId,
    editing: Boolean,
    nowEpochSec: Long = GooseSessionClocks.current().nowSec(),
    chosenOffset: ZoneOffset? = null,
): CaptureTimeState {
    val currentZdt = Instant.ofEpochSecond(currentEpochSec).atZone(zoneId)
    if (editing && chosenOffset == null && currentZdt.hour == hour && currentZdt.minute == minute) {
        return CaptureTimeState.Resolved(Instant.ofEpochSecond(currentEpochSec), zoneId)
    }
    val resolved = resolveCaptureTimeState(
        selectedDate = currentZdt.toLocalDate(),
        localTime = LocalTime.of(hour, minute),
        zoneId = zoneId,
        logical = false,
        chosenOffset = chosenOffset,
    )
    if (resolved is CaptureTimeState.Resolved && editing) {
        val bounded = boundEditedDoseEpochSec(resolved.instant.epochSecond, currentEpochSec, nowEpochSec)
        return CaptureTimeState.Resolved(Instant.ofEpochSecond(bounded), zoneId)
    }
    return resolved
}



internal fun resolveDefaultCaptureEpochSec(
    selectedDate: LocalDate,
    nowInstant: Instant = GooseSessionClocks.current().now(),
    zone: ZoneId = GooseSessionClocks.current().zone,
    logical: Boolean = true,
): Long {
    val window = captureWindowSec(selectedDate, zone, logical)
    if (nowInstant.epochSecond in window) return nowInstant.epochSecond
    return captureInstantSec(selectedDate, nowInstant.atZone(zone).toLocalTime(), zone, logical)
        .coerceIn(window).coerceAtMost(nowInstant.epochSecond)
}

internal fun boundEditedDoseEpochSec(candidate: Long, currentEpochSec: Long, nowEpochSec: Long): Long =
    candidate.coerceAtMost(maxOf(nowEpochSec, currentEpochSec))

internal fun applyCaptureTimestampEdit(
    currentStaging: IntakeStagingState,
    nextEpochSec: Long,
): Pair<Long, IntakeStagingState> =
    nextEpochSec to IntakeStagingReducer.updateTimestamp(currentStaging, nextEpochSec)

internal fun resolveStepperPreviewQuantity(
    amountText: String,
    unit: DoseUnit,
): Pair<Double?, DoseQuantity> {
    val parsed = amountText.replace(',', '.').toDoubleOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    return parsed to DoseQuantity(parsed ?: 0.0, unit)
}

enum class FoodPortionStepMode { SERVING, GRAMS }

data class FoodPortionUnitOption(
    val id: String,
    val label: String,
    val grams: Double,
    val portionLabel: String?,
    val mode: FoodPortionStepMode,
    val servingMultiplier: Double? = null,
)

object FoodPortionPresetResolver {
    private val LEADING_QTY_REGEX = Regex("""^\s*\d+(?:[./]\d+)?\s*(?:x|×)?\s*""", RegexOption.IGNORE_CASE)
    private val TRAILING_PAREN_GRAMS_REGEX = Regex("""\s*\([^)]*\)\s*$""")
    private val STANDARD_GRAM_PRESETS = listOf(50.0, 100.0, 150.0, 200.0)
    private val SERVING_MULTIPLIERS = listOf(0.5, 1.0, 1.5, 2.0, 3.0)

    fun extractHouseholdUnitBase(servingLabel: String?): String {
        if (servingLabel.isNullOrBlank()) return "serving"
        val withoutParens = TRAILING_PAREN_GRAMS_REGEX.replace(servingLabel.trim(), "")
        val stripped = LEADING_QTY_REGEX.replace(withoutParens, "").trim()
        if (stripped.isEmpty() || stripped.equals("g", true) || stripped.equals("ml", true)) return "serving"
        return if (stripped.length > 2 && stripped.endsWith("s", true) && !stripped.endsWith("ss", true)) {
            stripped.dropLast(1)
        } else stripped
    }

    fun formatHouseholdPortionLabel(multiplier: Double, servingLabel: String?): String {
        val base = extractHouseholdUnitBase(servingLabel)
        val multStr = formatCompactDecimal(multiplier)
        val unitWord = when {
            abs(multiplier - 1.0) < 0.01 || multiplier < 1.0 -> base
            base.endsWith("s", true) || base.endsWith("sh", true) || base.endsWith("ch", true) -> "${base}es"
            else -> "${base}s"
        }
        return "$multStr $unitWord"
    }

    fun resolveOptions(
        servingG: Double?,
        servingLabel: String?,
        lastGrams: Double? = null,
    ): List<FoodPortionUnitOption> {
        val out = mutableListOf<FoodPortionUnitOption>()
        val validServing = servingG?.takeIf { it.isFinite() && it > 0.0 }
        if (validServing != null) {
            for (mult in SERVING_MULTIPLIERS) {
                val grams = validServing * mult
                if (grams !in 5.0..2_500.0) continue
                val household = formatHouseholdPortionLabel(mult, servingLabel)
                out.add(FoodPortionUnitOption("srv_${formatCompactDecimal(mult)}", "$household · ${formatCompactDecimal(grams)}g", grams, household, FoodPortionStepMode.SERVING, mult))
            }
        }
        val validLast = lastGrams?.takeIf { it.isFinite() && it > 0.0 }
        if (validLast != null && out.none { abs(it.grams - validLast) < 0.5 }) {
            out.add(FoodPortionUnitOption("last_${validLast.roundToInt()}", "Last · ${formatCompactDecimal(validLast)}g", validLast, null, FoodPortionStepMode.GRAMS))
        }
        for (presetG in STANDARD_GRAM_PRESETS) {
            if (out.none { abs(it.grams - presetG) < 0.5 }) {
                val gInt = presetG.roundToInt()
                out.add(FoodPortionUnitOption("g_$gInt", "${gInt}g", presetG, null, FoodPortionStepMode.GRAMS))
            }
        }
        return out
    }

    fun stepPortion(
        currentGrams: Double,
        direction: Int,
        servingG: Double?,
        servingLabel: String?,
        preferServingStep: Boolean = servingG != null && servingG > 0.0,
    ): Pair<Double, String?> {
        val safeCurrent = currentGrams.takeIf { it.isFinite() && it > 0.0 } ?: (servingG ?: 100.0)
        if (direction == 0) return safeCurrent to null
        val validServing = servingG?.takeIf { it.isFinite() && it > 0.0 }
        if (preferServingStep && validServing != null) {
            val rawHalf = (safeCurrent / validServing) * 2.0
            val nextHalf = if (direction > 0) floor(rawHalf + 1e-6) + 1.0 else ceil(rawHalf - 1e-6) - 1.0
            val nextMult = (nextHalf / 2.0).coerceIn(0.25, 20.0)
            return (nextMult * validServing).coerceIn(5.0, 5_000.0) to formatHouseholdPortionLabel(nextMult, servingLabel)
        }
        val step = if (safeCurrent < 100.0 || (safeCurrent <= 100.0 && direction < 0)) 10.0 else 25.0
        return (safeCurrent + if (direction > 0) step else -step).coerceIn(5.0, 5_000.0) to null
    }

    fun inferFoodItemSource(foodId: String?): String {
        val id = foodId?.trim().orEmpty()
        return when {
            id.startsWith("bls:", true) -> "bls"
            id.startsWith("off:", true) -> "off"
            id.startsWith("recipe:", true) -> "recipe"
            id.startsWith("own:", true) -> "own"
            else -> "usda"
        }
    }

    fun reconstructItemFromEntryOrNull(
        entry: CoreFoodEntryView,
        catalogById: Map<String, CoreFoodItemView> = emptyMap(),
    ): CoreFoodItemView? {
        val fid = entry.foodId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        catalogById[fid]?.let { return it }
        val per100 = entry.per100g?.takeIf { it.isNotEmpty() } ?: return null
        val source = inferFoodItemSource(fid)
        val servingG = entry.grams?.takeIf { it.isFinite() && it > 0.0 }
        return CoreFoodItemView(
            id = fid,
            source = source,
            name = entry.name,
            brand = entry.brand,
            servingG = servingG,
            servingLabel = entry.portionLabel,
            per100g = per100,
            barcode = null,
        )
    }

    fun stageHabitEntries(
        habit: CoreFoodHabitView,
        catalogById: Map<String, CoreFoodItemView> = emptyMap(),
    ): List<StagedIntakeItem.Food> = stageEntriesList(habit.entries, "food:habit:${habit.kind}", "habit", catalogById)

    fun stageMealEntries(
        meal: CoreFoodMealView,
        catalogById: Map<String, CoreFoodItemView> = emptyMap(),
        origin: String = "copy",
    ): List<StagedIntakeItem.Food> = stageEntriesList(meal.entries, "food:meal:${meal.kind}:${meal.start}", origin, catalogById)

    fun stageComboParts(
        combo: CoreFoodComboSuggestionView,
        origin: String = "search",
    ): List<StagedIntakeItem.Food> = combo.parts.mapIndexed { idx, part ->
        val grams = part.suggestedGrams.coerceIn(1.0, 5_000.0)
        val scaled = part.item.scaled(grams)
        StagedIntakeItem.Food(
            key = "food:combo:${part.item.id}:$idx",
            label = part.item.name,
            grams = grams,
            portionLabel = part.portionLabel,
            origin = origin,
            quickKcal = (scaled["energy_kcal"] ?: 0.0).coerceAtLeast(1.0),
            quickProteinG = scaled["protein_g"],
            quickCarbsG = scaled["carbs_g"],
            quickFatG = scaled["fat_g"],
        )
    }

    private fun stageEntriesList(
        entries: List<CoreFoodEntryView>,
        keyPrefix: String,
        origin: String,
        catalogById: Map<String, CoreFoodItemView>,
    ): List<StagedIntakeItem.Food> = entries.mapIndexed { idx, entry ->
        val item = reconstructItemFromEntryOrNull(entry, catalogById)
        if (item != null) {
            val grams = (entry.grams?.takeIf { it.isFinite() && it > 0.0 } ?: item.servingG ?: 100.0).coerceIn(1.0, 5_000.0)
            val scaled = item.scaled(grams)
            StagedIntakeItem.Food(
                key = "$keyPrefix:${item.id}:$idx",
                label = item.name,
                grams = grams,
                portionLabel = entry.portionLabel,
                origin = origin,
                quickKcal = (scaled["energy_kcal"] ?: entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(1.0),
                quickProteinG = scaled["protein_g"] ?: entry.totals["protein_g"],
                quickCarbsG = scaled["carbs_g"] ?: entry.totals["carbs_g"],
                quickFatG = scaled["fat_g"] ?: entry.totals["fat_g"],
            )
        } else {
            val kcal = (entry.totals["energy_kcal"] ?: 0.0).coerceAtLeast(1.0)
            StagedIntakeItem.Food(
                key = "$keyPrefix:quick:${entry.id}:$idx", label = entry.name, origin = origin,
                quickKcal = kcal, quickProteinG = entry.totals["protein_g"],
                quickCarbsG = entry.totals["carbs_g"], quickFatG = entry.totals["fat_g"],
            )
        }
    }
}


