package com.noop.ui.goose

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import com.noop.data.SleepSession
import com.noop.core.CoreRead
import com.noop.core.CoreSleepSessions
import com.noop.core.SleepActions
import com.noop.core.StrictJsonObject
import org.json.JSONObject
import org.json.JSONArray
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch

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
    date: LocalDate, zone: ZoneId, mergedSpans: List<Pair<Long, Long>>?, wakeTarget: CoreRead.WakeTarget?,
    actions: SleepActions = SleepActions.shared,
    readLayer: (Boolean, Long, Long) -> List<SleepSession>? = { computed, from, to ->
        CoreSleepSessions.union(computed, from, to, 4000, "")
    },
): List<NightActions> {
    if (!actions.readerIntegrated || mergedSpans.isNullOrEmpty()) return emptyList()
    val dayStart = date.atStartOfDay(zone).toEpochSecond()
    fun layer(computed: Boolean) = readLayer(computed, dayStart - 86_400, dayStart + 2 * 86_400)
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
internal fun GooseSleepSettlingStrip(
    message: String,
    wakeGroup: NightActions?,
    actions: SleepActions = SleepActions.shared,
) {
    val tokens = GooseTheme.tokens
    val scope = rememberCoroutineScope()
    val owner = wakeGroup?.blocks?.firstOrNull()?.scope
    val controls = remember(wakeGroup, actions) {
        if (wakeGroup != null && actions.readerIntegrated) {
            actions.controls(wakeGroup, wakeSlot = true, settling = true)
        } else {
            emptySet()
        }
    }
    var busy by remember(owner) { mutableStateOf(false) }
    var error by remember(wakeGroup) {
        mutableStateOf((wakeGroup?.overrides as? SleepActions.Result.Failure)?.reason)
    }

    fun submit(action: suspend () -> SleepActions.Result) {
        if (busy) return
        busy = true
        scope.launch {
            try {
                error = (action() as? SleepActions.Result.Failure)?.reason
            } finally {
                busy = false
            }
        }
    }

    val wakeTarget = wakeGroup?.wakeTarget
    val canProcess = SleepControl.Process in controls && wakeTarget != null
    val canClear = SleepControl.Clear in controls && owner != null

    Column(modifier = Modifier.fillMaxWidth()) {
        GooseStatusStrip(
            title = if (busy) "Updating sleep" else message,
            detail = "Sleep stages & recovery publish once overnight data settles",
            dotColor = tokens.signalSleep,
            actionLabel = when {
                busy -> null
                canProcess -> "PROCESS NOW"
                canClear -> "CLEAR"
                else -> null
            },
            onAction = when {
                busy -> null
                canProcess -> {
                    { submit { actions.confirm(wakeTarget!!) } }
                }
                canClear -> {
                    { submit { actions.clear(owner!!) } }
                }
                else -> null
            },
        )
        error?.let {
            GooseStatusStrip(it.message, dotColor = tokens.signalWarning)
        }
    }
}

@Composable
internal fun GooseSleepEditOverridesSection(
    nightActions: List<NightActions>,
    actions: SleepActions = SleepActions.shared,
) {
    if (!actions.readerIntegrated || nightActions.isEmpty()) return
    val actionable = remember(nightActions, actions) {
        nightActions.filter { na ->
            val mergeControls = actions.controls(na, wakeSlot = false, settling = false)
            val wakeControls = actions.controls(na, wakeSlot = true, settling = false)
            mergeControls.isNotEmpty() || SleepControl.Clear in wakeControls || na.overrides is SleepActions.Result.Failure
        }
    }
    if (actionable.isEmpty()) return
    val tokens = GooseTheme.tokens
    Spacer(Modifier.height(14.dp))
    GooseHairlineDivider(color = tokens.borderGridRule)
    Spacer(Modifier.height(10.dp))
    Text("SLEEP OVERRIDES", style = GooseType.MonoLabel.copy(color = tokens.contentTertiary))
    Spacer(Modifier.height(8.dp))
    actionable.forEach { na ->
        if (SleepControl.Clear in actions.controls(na, wakeSlot = true, settling = false)) {
            GooseSleepActions(na, wakeSlot = true, settling = false, actions = actions)
            Spacer(Modifier.height(6.dp))
        }
        GooseSleepActions(na, wakeSlot = false, settling = false, actions = actions)
    }
}

@Composable
internal fun GooseSleepActions(
    night: NightActions,
    wakeSlot: Boolean,
    settling: Boolean = false,
    actions: SleepActions = SleepActions.shared,
) {
    val tokens = GooseTheme.tokens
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
            try { error = (action() as? SleepActions.Result.Failure)?.reason } finally { busy = false }
        }
    }
    Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (wakeSlot) {
            if (SleepControl.Clear in controls) {
                GooseGhostButton(
                    text = "Clear confirmation",
                    enabled = !busy,
                    containerColor = tokens.surfaceInstrument,
                    borderColor = tokens.borderHairline,
                    onClick = { submit { actions.clear(owner) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            if (SleepControl.Process in controls && night.wakeTarget != null) {
                GooseGhostButton(
                    text = "Process now",
                    enabled = !busy,
                    accent = tokens.signalSleep,
                    containerColor = tokens.surfaceInstrument,
                    borderColor = tokens.borderHairline,
                    onClick = { submit { actions.confirm(night.wakeTarget) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        } else if (SleepControl.Unmerge in controls) {
            GooseGhostButton(
                text = "Unmerge",
                enabled = !busy,
                containerColor = tokens.surfaceInstrument,
                borderColor = tokens.borderHairline,
                onClick = { submit { actions.unmerge(owner) } },
                modifier = Modifier.fillMaxWidth(),
            )
        } else if (SleepControl.Merge in controls) {
            GooseGhostButton(
                text = "Merge split sleep",
                enabled = !busy,
                containerColor = tokens.surfaceInstrument,
                borderColor = tokens.borderHairline,
                onClick = { preview = !preview },
                modifier = Modifier.fillMaxWidth(),
            )
            if (preview) {
                var selected by remember(blocks) { mutableStateOf(blocks.take(2).map { it.id }.toSet()) }
                val chosen = blocks.filter { it.id in selected }
                blocks.forEach { block ->
                    val isChecked = block.id in selected
                    val canToggle = !busy && (isChecked || selected.size < 64)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(tokens.surfaceInstrument)
                            .border(
                                0.5.dp,
                                if (isChecked) tokens.signalSleep else tokens.borderHairline,
                                RoundedCornerShape(8.dp),
                            )
                            .semantics { stateDescription = if (isChecked) "Selected" else "Not selected" }
                            .clickable(enabled = canToggle, role = Role.Checkbox) {
                                selected = if (isChecked) selected - block.id else selected + block.id
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            modifier = Modifier
                                .size(18.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(if (isChecked) tokens.signalSleep else tokens.surfaceCanvas)
                                .border(
                                    0.75.dp,
                                    if (isChecked) tokens.signalSleep else tokens.borderGridRule,
                                    RoundedCornerShape(4.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (isChecked) {
                                Icon(
                                    imageVector = Icons.Rounded.Check,
                                    contentDescription = null,
                                    tint = tokens.contentOnPrimarySurface,
                                    modifier = Modifier.size(12.dp),
                                )
                            }
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(
                            text = "${GooseLogic.formatEpochTime(block.start)} – ${GooseLogic.formatEpochTime(block.end)}",
                            style = GooseType.MonoCaption.copy(color = tokens.contentPrimary),
                        )
                    }
                }
                val gaps = chosen.zipWithNext { a, b -> b.start - a.end }
                if (gaps.isNotEmpty()) {
                    Text(
                        text = if (gaps.any { it < 0 }) "Overlapping blocks" else "Gap · ${GooseLogic.formatDurationMinutes(gaps.sum() / 60.0)}",
                        style = GooseType.MonoCaption.copy(color = tokens.contentSecondary),
                    )
                }
                GooseGhostButton(
                    text = "Confirm merge",
                    enabled = !busy && chosen.size >= 2 && gaps.none { it < 0 },
                    accent = tokens.signalSleep,
                    containerColor = tokens.surfaceInstrument,
                    borderColor = tokens.borderHairline,
                    onClick = { submit { actions.merge(owner, chosen) } },
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        if (busy) GooseStatusStrip("Updating sleep")
        if (!wakeSlot || settling || overrides?.wake != null) error?.let { GooseStatusStrip(it.message, dotColor = tokens.signalWarning) }
    }
}
