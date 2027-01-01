package com.noop.ui.recovery

import kotlin.math.roundToInt
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.core.CoreRead
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreHistoryRebuild
import com.noop.core.ReadResult
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.StateSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.time.LocalDate

/**
 * What a page that shows a score has to say about its own figures. [banner] stands on the page. [reason] stands with a
 * missing value in place of "none": the read failed, the day waits for its first pass, or it waits to be worked out again.
 */
data class ScoreGap(val banner: GooseMissing? = null, val reason: GooseMissing? = null)

internal fun scoreGap(
    failed: Boolean,
    rebuild: CoreHistoryRebuild.Rebuild?,
    day: LocalDate?,
    beingWorkedOut: Boolean = false,
): ScoreGap {
    if (failed) return ScoreGap(GooseMissing.NotLoaded, GooseMissing.NotLoaded)
    val again = rebuild?.let { GooseMissing.Rebuilding(it.daysDone, it.daysTotal) }
    if (beingWorkedOut) return ScoreGap(again ?: GooseMissing.BeingWorkedOut, GooseMissing.BeingWorkedOut)
    if (rebuild == null || again == null) return ScoreGap()
    return ScoreGap(again, again.takeIf { day != null && rebuild.waits(day) })
}

private data class ScoreGapRequestState(
    val requestToken: Any,
    val failed: Boolean = false,
    val rebuild: CoreHistoryRebuild.Rebuild? = null,
    val waiting: Boolean = false,
)

/**
 * The gap of a page about [day] (null for a page about a history). Observes only the current request's typed
 * responses instead of a process-wide failure counter (`DC-DUR-830..832`). Sample data has none.
 */
@Composable
internal fun rememberScoreGap(day: LocalDate?, sample: Boolean, vararg loadKeys: Any?): ScoreGap {
    val revision by TrendsAndPhysiologyStore.dataRevision.collectAsState()
    val requestToken = remember(day, revision, sample, *loadKeys) { Any() }
    val callerFailed = remember(sample, *loadKeys) {
        !sample && loadKeys.any { it is ReadResult.Failed || it === RecoveryRead.NotLoaded }
    }
    var state by remember {
        mutableStateOf(ScoreGapRequestState(requestToken = requestToken, failed = callerFailed))
    }
    val currentState = if (state.requestToken === requestToken) {
        state
    } else {
        ScoreGapRequestState(requestToken = requestToken, failed = callerFailed)
    }

    LaunchedEffect(requestToken) {
        if (sample) {
            state = ScoreGapRequestState(requestToken = requestToken)
            return@LaunchedEffect
        }
        state = ScoreGapRequestState(requestToken = requestToken, failed = callerFailed)
        val workedOutResult = if (day != null) {
            withContext(Dispatchers.IO) { CoreRead.isBeingWorkedOutResult(day.toString()) }
        } else {
            ReadResult.Ready(false)
        }
        val waiting = workedOutResult.valueOrNull() == true
        val workedOutFailed = workedOutResult is ReadResult.Failed

        do {
            val rebuildResult = withContext(Dispatchers.IO) { CoreHistoryRebuild.readResult() }
            val rebuild = rebuildResult.valueOrNull()
            val failed = callerFailed || workedOutFailed || rebuildResult is ReadResult.Failed
            state = ScoreGapRequestState(
                requestToken = requestToken,
                failed = failed,
                rebuild = rebuild,
                waiting = waiting,
            )
            if (rebuild != null) {
                delay(REBUILD_ASK_AGAIN_MS)
            }
        } while (state.requestToken === requestToken && state.rebuild != null)
    }
    return scoreGap(currentState.failed, currentState.rebuild, day, currentState.waiting)
}

private const val REBUILD_ASK_AGAIN_MS = 15_000L

@Composable
internal fun ScoreGapNotice(gap: ScoreGap, modifier: Modifier = Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
    val banner = gap.banner ?: return
    GooseState(
        StateSpec(
            kind = StateSpec.Kind.StatusBanner,
            message = banner.text,
            status = if (banner == GooseMissing.NotLoaded) StateSpec.Status.Warning else StateSpec.Status.Syncing,
        ),
    ) {}
}

/**
 * Said beside a strain or zones that stand on the nights around a day because the day has no resting heart rate of its
 * own. Null when the day's own night gave it.
 */
internal fun restingFromNightsNote(rate: CoreRead.RestingHeartRate?, dates: GooseDateFormats): String? {
    if (rate == null || rate.source != "nightsAround") return null
    fun day(iso: String) = runCatching { dates.dayMonth(LocalDate.parse(iso)) }.getOrDefault(iso)
    val from = if (rate.nights == 1) "the night of ${day(rate.firstNight)}"
        else "${rate.nights} nights, ${day(rate.firstNight)} to ${day(rate.lastNight)}"
    return "Resting heart rate ${rate.bpm.roundToInt()} bpm from $from"
}
