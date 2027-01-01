package com.noop.ui.recovery

import com.noop.analytics.Baselines
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.RecoveryUiState
import com.noop.ui.designsystem.*
import androidx.compose.runtime.Immutable
import com.noop.analytics.IllnessSignalEngine
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal const val SICK_JOURNAL_QUESTION: String = "Did you feel sick or ill?"
internal val UNWELL_JOURNAL_WORD_REGEX: Regex =
    Regex("""\b(sick|ill|illness|fever)\b""", RegexOption.IGNORE_CASE)

internal fun isUnwellJournalQuestion(question: String): Boolean =
    UNWELL_JOURNAL_WORD_REGEX.containsMatchIn(question)

internal const val SICK_TAG_NOT_SAVED = "Not saved. Try again."
internal const val SICK_TAG_HELD_BY_ANOTHER_ANSWER = "Still tagged by another journal answer for this day"

/** Where the sick switch stands after a press, and what the page has to say about it. */
internal data class SickTagResult(val flags: RadarJournalFlags, val note: String?)

/**
 * One press of the sick switch. On stores the sick answer; off takes back that answer only, so an imported or another
 * answer that says sick still holds the tag. A write that fails leaves the switch where it was.
 */
internal suspend fun pressSickTag(
    before: RadarJournalFlags,
    write: suspend (sick: Boolean) -> Boolean,
    read: suspend () -> RadarJournalFlags,
): SickTagResult {
    val sick = !before.sick
    if (!write(sick)) return SickTagResult(before, SICK_TAG_NOT_SAVED)
    val after = read()
    return SickTagResult(after, SICK_TAG_HELD_BY_ANOTHER_ANSWER.takeIf { !sick && after.sick })
}

/** [pressSickTag] on the stored journal of [day]. */
internal suspend fun pressStoredSickTag(viewModel: com.noop.ui.AppViewModel, day: LocalDate, before: RadarJournalFlags): SickTagResult =
    pressSickTag(
        before = before,
        write = { sick ->
            val saved = if (sick) {
                TrendsAndPhysiologyStore.writeNativeJournalAnswer(viewModel.repo, day.toString(), SICK_JOURNAL_QUESTION, true)
            } else {
                TrendsAndPhysiologyStore.clearNativeJournalAnswer(viewModel.repo, day.toString(), SICK_JOURNAL_QUESTION)
            }
            if (saved.isSuccess) TrendsAndPhysiologyStore.noteDataChanged()
            saved.isSuccess
        },
        read = { loadRadarJournalFlags(viewModel, day) },
    )

internal fun sickToggleLabel(taggedSick: Boolean, isToday: Boolean): String = when {
    taggedSick -> "Tagged Unwell"
    isToday -> "Tag Unwell Today"
    else -> "Tag Unwell"
}

internal fun isRestModeActiveForDate(
    window: RestWindow?,
    selectedDate: LocalDate,
    today: LocalDate,
    nowEpochMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
): Boolean {
    if (window == null || selectedDate.isAfter(today)) return false
    if (selectedDate == today) return window.active(nowEpochMs)
    val activatedDate = Instant.ofEpochMilli(window.activatedAtEpochMs).atZone(zone).toLocalDate()
    if (selectedDate.isBefore(activatedDate)) return false
    val expiresMs = window.expiresAtEpochMs ?: return true
    val lastActiveDate = Instant.ofEpochMilli((expiresMs - 1L).coerceAtLeast(window.activatedAtEpochMs))
        .atZone(zone)
        .toLocalDate()
    return !selectedDate.isAfter(lastActiveDate)
}

@Immutable
internal data class TodayAnomalyBannerModel(
    val title: String,
    val detail: String?,
    val isAlertTone: Boolean,
)

internal fun resolveTodayAnomalyBanner(
    recoveryState: RecoveryUiState,
    radarModel: GooseDeviationRadarMath.DeviationRadarUiModel?,
): TodayAnomalyBannerModel? {
    val scored = recoveryState as? RecoveryUiState.Scored
    val feverFlagged = scored?.feverFlagged == true
    val illnessLevel = radarModel?.illnessResult?.level
    val restActive = radarModel?.restModeActive == true
    val multiSignal = illnessLevel == IllnessSignalEngine.Level.RAISED ||
        illnessLevel == IllnessSignalEngine.Level.ALREADY_UNWELL

    if (!feverFlagged && !multiSignal && !restActive) return null

    if (restActive && !feverFlagged && !multiSignal) {
        return TodayAnomalyBannerModel(
            title = "Rest Mode · Baselines protected · Strain target 0.0-6.0",
            detail = "28-day HRV and RHR baselines quarantined while resting",
            isAlertTone = false,
        )
    }

    if (feverFlagged && scored != null) {
        val baseTitle = scored.feverBannerTitle ?: "Elevated skin temp"
        val shifted = radarModel?.shiftedCount ?: 0
        val measured = radarModel?.measuredCount ?: 0
        val title = if (shifted >= 2 && measured >= 2) {
            "$baseTitle · $shifted of $measured vitals shifted"
        } else {
            baseTitle
        }
        val detail = if (restActive) {
            "Rest Mode active · ${scored.feverBannerDetail ?: "Baselines protected"}"
        } else {
            scored.feverBannerDetail
        }
        return TodayAnomalyBannerModel(
            title = title,
            detail = detail,
            isAlertTone = shifted >= 2,
        )
    }

    val headline = radarModel?.statusHeadline ?: "Multiple overnight vitals shifted"
    val detail = if (restActive) {
        "Rest Mode · Baselines protected · Strain target 0.0-6.0"
    } else {
        radarModel?.illnessResult?.firedSignals
            ?.takeIf { it.isNotEmpty() }
            ?.joinToString(" · ")
    }
    return TodayAnomalyBannerModel(
        title = headline,
        detail = detail,
        isAlertTone = illnessLevel == IllnessSignalEngine.Level.RAISED,
    )
}

@Immutable
internal data class RadarJournalFlags(
    val sick: Boolean = false,
    val alcohol: Boolean = false,
    val stress: Boolean = false,
    val sauna: Boolean = false,
    val matchedSickQuestions: List<String> = emptyList(),
)

internal fun computeRadarJournalFlags(entries: List<com.noop.data.JournalEntry>): RadarJournalFlags {
    val matchedSick = entries
        .filter { it.answeredYes && isUnwellJournalQuestion(it.question) }
        .map { it.question }
        .distinct()
    val alcohol = entries.any { it.answeredYes && it.question.contains("alcohol", ignoreCase = true) }
    val stress = entries.any { it.answeredYes && it.question.contains("stress", ignoreCase = true) }
    val sauna = entries.any { it.answeredYes && it.question.contains("sauna", ignoreCase = true) }
    return RadarJournalFlags(
        sick = matchedSick.isNotEmpty(),
        alcohol = alcohol,
        stress = stress,
        sauna = sauna,
        matchedSickQuestions = matchedSick,
    )
}

internal fun shouldLoadChildRadarJournalFlags(
    hasPreloadedFlags: Boolean,
    mutationTick: Int,
    handledMutationTick: Int = 0,
): Boolean = !hasPreloadedFlags || mutationTick > handledMutationTick

