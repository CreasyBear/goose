package com.noop.ui.sleep

import com.noop.domain.GooseLogic

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.noop.core.NightRef
import com.noop.core.SleepActions
import com.noop.core.StrictJsonObject
import com.noop.data.CoreReadSleepBlock
import com.noop.data.CoreReadWakeTarget
import com.noop.data.SleepSession
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.ui.designsystem.Action
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GoosePill
import com.noop.ui.designsystem.GooseRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.PillSpec
import com.noop.ui.designsystem.RowSpec
import com.noop.ui.designsystem.StateSpec
import com.noop.ui.designsystem.rememberGooseDateFormats
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

internal data class NightActions(
    val blocks: List<SleepActions.Block>,
    val overrides: SleepActions.Result,
    val wakeTarget: SleepActions.Block? = null,
) {
    val containsWakeCandidate get() = wakeTarget != null
}

// StoreReader keeps an edited computed block on an imported wake day only for binary (unstaged) sleep.
// Match SleepStageTotals' native minute dictionary and timestamped-segment shapes.
private fun SleepSession.isBinaryNap(): Boolean? {
    if (!userEdited || stagesJSON == null) return false
    fun number(value: Any?): Number? = when (value) {
        null -> null
        true -> 1
        false -> 0
        is Long -> value
        else -> StrictJsonObject.finiteDouble(value)
    }
    return when (val stages = StrictJsonObject.parseValue(stagesJSON)) {
        null -> null // An undecodable edited record cannot establish that the canonical merge excluded it.
        is JSONObject -> {
            fun minutes(key: String) = number(stages.opt(key))?.toDouble() ?: 0.0
            val asleep = minutes("asleep")
            asleep > 0 && minutes("light") == 0.0 && minutes("deep") == 0.0 && minutes("rem") == 0.0 &&
                (asleep + minutes("awake") > 0 || minutes("unscored") > 0)
        }
        is JSONArray -> {
            var asleep = false
            for (i in 0 until stages.length()) {
                val segment = stages.optJSONObject(i) ?: return false
                val start = number(segment.opt("start"))?.toLong() ?: continue
                val end = number(segment.opt("end"))?.toLong() ?: continue
                if (end <= start) continue
                when (segment.opt("stage")) {
                    "asleep" -> asleep = true
                    "light", "deep", "rem" -> return false
                }
            }
            asleep
        }
        else -> false
    }
}

internal suspend fun loadNightActions(
    date: LocalDate, zone: ZoneId, mergedSpans: List<Pair<Long, Long>>?, wakeTarget: CoreReadWakeTarget?,
    actions: SleepActions = SleepActions.shared,
    readLayer: suspend (Boolean, Long, Long) -> List<SleepSession>? = { computed, from, to ->
        TrendsAndPhysiologyStore.readSleepSessionsUnion(computed, from, to, 4000, "")
    },
): List<NightActions> {
    if (!actions.readerIntegrated || mergedSpans.isNullOrEmpty()) return emptyList()
    val dayStart = date.atStartOfDay(zone).toEpochSecond()
    suspend fun layer(computed: Boolean) = readLayer(computed, dayStart - 86_400, dayStart + 2 * 86_400)
    val imported = layer(false) ?: return emptyList()
    val computed = layer(true) ?: return emptyList()
    // Each union already applies StoreReader.dedupBlocks within its own layer.
    fun onWakeDay(row: SleepSession) = java.time.Instant.ofEpochSecond(row.endTs).atZone(zone).toLocalDate() == date
    val importedToday = imported.filter(::onWakeDay)
    val computedToday = computed.filter(::onWakeDay)
    if (importedToday.any { it.deviceId.isBlank() } || computedToday.any { it.deviceId.isBlank() }) return emptyList()
    val keptComputed = if (importedToday.isEmpty()) computedToday else computedToday.filter { it.isBinaryNap() ?: return emptyList() }
    val rows = (importedToday + keptComputed).map { SleepActions.Block.from(it, zone) }.sortedBy { it.start }
    val spans = rows.map { it.start to it.end }.toSet()
    if (rows.distinctBy { it.id }.size != rows.size || spans.size != rows.size ||
        mergedSpans.size != rows.size || mergedSpans.toSet() != spans) return emptyList()
    val wake = rows.singleOrNull { it.id == wakeTarget?.sessionId && it.end == wakeTarget.endTs }
    return rows.groupBy { it.scope }.map { (scope, group) ->
        NightActions(group, actions.list(scope), wakeTarget = wake?.takeIf { it.scope == scope })
    }
}

internal suspend fun loadProjectedNightActions(
    ref: NightRef?, blocks: List<CoreReadSleepBlock>, wakeTarget: CoreReadWakeTarget?,
    actions: SleepActions = SleepActions.shared,
): List<NightActions> {
    if (ref == null || !ref.valid || blocks.isEmpty() || !actions.readerIntegrated) return emptyList()
    val scope = SleepActions.Scope(ref.ownerId, LocalDate.parse(ref.logicalDay))
    val rows = blocks.map { SleepActions.Block(scope, it.detectedStartTs, it.startTs, it.endTs) }
    val wake = rows.singleOrNull { it.id == wakeTarget?.sessionId && it.end == wakeTarget.endTs }
    return listOf(NightActions(rows, actions.list(scope), wake))
}

internal const val SLEEP_RECORD_UNAVAILABLE = "This sleep record is no longer available."

internal enum class SleepControl { Process, Clear, Merge, Unmerge }

internal fun SleepActions.controls(night: NightActions, wakeSlot: Boolean, settling: Boolean): Set<SleepControl> {
    val records = night.overrides as? SleepActions.Result.Overrides ?: return emptySet()
    if (!readerIntegrated) return emptySet()
    return buildSet {
        if (wakeSlot) {
            if (records.wake != null) add(SleepControl.Clear)
            if (settling && night.wakeTarget != null && records.wake?.active(night.wakeTarget) != true) add(SleepControl.Process)
        } else if (records.split) add(SleepControl.Unmerge)
        else if (night.blocks.size >= 2) add(SleepControl.Merge)
    }
}

@Composable
internal fun GooseSleepActions(
    night: NightActions,
    wakeSlot: Boolean,
    settling: Boolean = false,
    actions: SleepActions = SleepActions.shared,
    execute: suspend (suspend () -> SleepActions.Result) -> SleepActions.Result = { it() },
) {
    val tokens = GooseTheme.tokens
    val dates = rememberGooseDateFormats()
    val zone = remember { ZoneId.systemDefault() }
    val blocks = night.blocks
    val owner = blocks.first().scope
    val overrides = night.overrides as? SleepActions.Result.Overrides
    val controls = actions.controls(night, wakeSlot, settling)
    if (!actions.readerIntegrated) return
    val scope = rememberCoroutineScope()
    var busy by remember(owner) { mutableStateOf(false) }
    var error by remember(night) { mutableStateOf((night.overrides as? SleepActions.Result.Failure)?.reason) }
    var preview by remember(night) { mutableStateOf(false) }
    fun submit(action: suspend () -> SleepActions.Result) {
        if (busy) return
        busy = true
        scope.launch {
            try { error = (execute(action) as? SleepActions.Result.Failure)?.reason } finally { busy = false }
        }
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(GooseSpacing.S8)) {
        if (wakeSlot) {
            if (SleepControl.Clear in controls) {
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("clear_confirm", "Clear confirmation", enabled = !busy))), Modifier.fillMaxWidth()) {
                    submit { actions.clear(owner) }
                }
            }
            if (SleepControl.Process in controls && night.wakeTarget != null) {
                GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("process_now", "Process now", enabled = !busy))), Modifier.fillMaxWidth()) {
                    submit { actions.confirm(night.wakeTarget) }
                }
            }
        } else if (SleepControl.Unmerge in controls) {
            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("unmerge_sleep", "Unmerge", enabled = !busy))), Modifier.fillMaxWidth()) {
                submit { actions.unmerge(owner) }
            }
        } else if (SleepControl.Merge in controls) {
            GoosePill(PillSpec(PillSpec.Kind.Glass, listOf(Action("merge_sleep_preview", "Merge split sleep", enabled = !busy))), Modifier.fillMaxWidth()) {
                preview = !preview
            }
            if (preview) {
                var selected by remember(blocks) { mutableStateOf(blocks.take(2).map { it.id }.toSet()) }
                val chosen = blocks.filter { it.id in selected }
                blocks.forEach { block ->
                    val isChecked = block.id in selected
                    val toggleEnabled = !busy && (isChecked || selected.size < 64)
                    GooseRow(
                        RowSpec(
                            RowSpec.Mode.Standard,
                            dates.timeRange(Instant.ofEpochSecond(block.start), Instant.ofEpochSecond(block.end), zone),
                            accessory = RowSpec.Accessory.Switch(isChecked, Action("merge_block_${block.id}", "Select sleep block", enabled = toggleEnabled, selected = isChecked)),
                        ),
                        {},
                        {},
                    ) { if (toggleEnabled) selected = if (isChecked) selected - block.id else selected + block.id }
                }
                val gaps = chosen.zipWithNext { a, b -> b.start - a.end }
                val totalGapSeconds = gaps.sum()
                if (gaps.isNotEmpty()) {
                    CoreText(
                        text = if (gaps.any { it < 0 }) "Overlapping blocks" else "Gap · ${GooseLogic.formatDurationMinutes(totalGapSeconds / 60.0)}",
                        size = 12,
                        color = tokens.contentSecondary,
                    )
                }
                GoosePill(
                    PillSpec(PillSpec.Kind.Glass, listOf(Action("confirm_merge", "Confirm merge", enabled = !busy && chosen.size >= 2 && gaps.none { it < 0 }))),
                    Modifier.fillMaxWidth(),
                ) { submit { actions.merge(owner, chosen) } }
            }
        }
        if (busy) GooseState(StateSpec(StateSpec.Kind.Loading, message = "Updating sleep")) {}
        if (!wakeSlot || settling || overrides?.wake != null) {
            error?.let { GooseState(StateSpec(StateSpec.Kind.ErrorRetry, message = it.message, status = StateSpec.Status.Warning)) {} }
        }
    }
}
