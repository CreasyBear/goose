package com.noop.ui.trends

import com.noop.ui.presenter.loadSnapshot
import com.noop.ui.presenter.rememberGooseSnapshot
import com.noop.ui.presenter.rememberGooseSnapshotKeyInputs

import com.noop.data.GooseSnapshotKeys

import com.noop.domain.GooseLogic

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.ui.AppViewModel
import com.noop.ui.Vital
import com.noop.ui.VitalDirection
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.recovery.VitalBandsBridge
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.HealthMonitorUiModel
import com.noop.ui.recovery.RadarJournalFlags
import com.noop.ui.recovery.loadRadarJournalFlags
import com.noop.ui.latestVitals
import com.noop.biohack.logicalDayNow
import com.noop.analytics.VitalBands
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.DailyMetric
import com.noop.prefs.NoopPrefs
import com.noop.prefs.UnitPrefs
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate

private data class HealthMonitorSnapshot(
    val journalFlags: RadarJournalFlags,
    val spo2ByDay: Map<String, Double>,
)

private suspend fun loadHealthMonitorSnapshot(viewModel: AppViewModel, date: LocalDate): HealthMonitorSnapshot {
    if (com.noop.ui.today.GooseSampleSandbox.isSampleActive(viewModel.getApplication())) {
        return HealthMonitorSnapshot(journalFlags = RadarJournalFlags(), spo2ByDay = emptyMap())
    }
    return HealthMonitorSnapshot(
        journalFlags = loadRadarJournalFlags(viewModel, date),
        spo2ByDay = GooseSpo2Data.loadHealthConnectSpo2ByDay(viewModel, date.minusDays(89).toString(), date.toString()),
    )
}

@Composable
private fun rememberHealthMonitorSnapshot(viewModel: AppViewModel, date: LocalDate): HealthMonitorSnapshot? {
    val inputs = rememberGooseSnapshotKeyInputs(viewModel)
    val cache = viewModel.gooseSnapshots
    val healthConnectLastSync by viewModel.hcLastSync.collectAsStateWithLifecycle()
    val cacheKey = GooseSnapshotKeys.health(
        inputs, date.toEpochDay(), com.noop.biohack.logicalDayNow().toEpochDay(),
        "${TrendsAndPhysiologyStore.isCoreAvailable}|$healthConnectLastSync",
    )
    var snapshot by key(date) {
        rememberGooseSnapshot<HealthMonitorSnapshot>(cache, cacheKey)
    }
    LaunchedEffect(cacheKey) {
        snapshot = cache.loadSnapshot(cacheKey, approxBytes = { 512L + 96L * it.spo2ByDay.size }) {
            loadHealthMonitorSnapshot(viewModel, date)
        }
    }
    return snapshot
}

internal data class HealthModelBundle(
    val vitals: List<Vital>,
    val model: HealthMonitorUiModel,
    val hasRawSpo2: Boolean,
    val hcSpo2ByDay: Map<String, Double>,
    val journalFlags: RadarJournalFlags,
)

/** One place builds the Health Monitor's model, so Trends' row and the Health page quote the same count. */
@Composable
internal fun rememberHealthModelBundle(viewModel: AppViewModel, selectedDate: LocalDate): HealthModelBundle {
    val context = LocalContext.current
    val days by viewModel.recentDays.collectAsStateWithLifecycle()
    val spo2CandidateByDay by viewModel.spo2CandidateByDay.collectAsStateWithLifecycle()
    val hrvOverCountByDay by viewModel.hrvOverCountByDay.collectAsStateWithLifecycle()
    val health = rememberHealthMonitorSnapshot(viewModel, selectedDate)
    val radarJournalFlags = health?.journalFlags ?: RadarJournalFlags()
    val hcSpo2ByDay = health?.spo2ByDay.orEmpty()
    val tempUnit = remember { UnitPrefs.temperature(context) }
    val spo2Toggle = remember { NoopPrefs.spo2CandidateDisplay(context) }
    val vitals = remember(days, selectedDate, spo2CandidateByDay, hrvOverCountByDay, tempUnit, spo2Toggle, hcSpo2ByDay) {
        latestVitals(
            days = days,
            tempUnit = tempUnit,
            spo2CandidateByDay = spo2CandidateByDay,
            spo2ToggleOn = spo2Toggle,
            hrvOverCountByDay = hrvOverCountByDay,
            asOfDay = selectedDate.toString(),
            hcSpo2ByDay = hcSpo2ByDay,
        )
            .filter { it.key != "spo2raw" }
            .sortedBy {
                listOf("hrv", "rhr", "resp", "spo2", "skin").indexOf(it.key).let { i -> if (i < 0) 99 else i }
            }
    }
    val hasRawSpo2 = spo2CandidateByDay[selectedDate.toString()] != null
    val healthModel = remember(selectedDate, days, vitals, hasRawSpo2, radarJournalFlags, hcSpo2ByDay, tempUnit) {
        HealthMonitorReducer.evaluate(
            selectedDate = selectedDate,
            days = days,
            vitals = vitals,
            // NoopPrefs.spo2CandidateDisplay gates unverified candidate estimates, not the strap SpO2 sensor.
            spo2ToggleEnabled = true,
            hasRawSpo2Records = hasRawSpo2,
            userLoggedFeverOrSick = radarJournalFlags.sick,
            confounderAlcohol = radarJournalFlags.alcohol,
            confounderStress = radarJournalFlags.stress,
            hcSpo2ByDay = hcSpo2ByDay,
            temp = tempUnit,
        )
    }
    return HealthModelBundle(vitals, healthModel, hasRawSpo2, hcSpo2ByDay, radarJournalFlags)
}

internal fun buildHealthMonitorBulletPopulationFallback(
    vitals: List<Vital>,
    spo2State: Spo2HonestyGuard.Spo2NightState,
): Map<String, VitalBandsBridge.VitalBulletBounds?> = LinkedHashMap<String, VitalBandsBridge.VitalBulletBounds?>(vitals.size).apply {
    for (v in vitals) {
        val metric = GooseMetricKey.fromVitalKey(v.key)
        val allowPlot = when (v.key) {
            "spo2" -> VitalBandsBridge.allowSpo2Plot(v.isEstimate, v.direction == VitalDirection.NO_DATA, spo2State)
            else -> !v.isEstimate && v.direction != VitalDirection.NO_DATA
        }
        put(v.key, VitalBandsBridge.buildBulletBounds(metric, null, v.value, allowPlot))
    }
}

internal suspend fun loadHealthMonitorBulletMapFromCore(
    days: List<DailyMetric>,
    selectedDate: LocalDate,
    vitals: List<Vital>,
    spo2State: Spo2HonestyGuard.Spo2NightState,
    hcSpo2ByDay: Map<String, Double> = emptyMap(),
): Map<String, VitalBandsBridge.VitalBulletBounds?> {
    val parsedDays = days.mapNotNull { dm ->
        com.noop.core.runCatchingCancellable { LocalDate.parse(dm.day) }.getOrNull()?.let { it to dm }
    }.sortedBy { it.first }

    val requests = vitals.map { v ->
        val metric = GooseMetricKey.fromVitalKey(v.key)
        val targetDay = v.readingDay?.let { com.noop.core.runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: selectedDate
        val allowPlot = when (v.key) {
            "spo2" -> VitalBandsBridge.allowSpo2Plot(
                isEstimate = v.isEstimate,
                isNoData = v.direction == VitalDirection.NO_DATA,
                state = spo2State,
            )
            else -> !v.isEstimate && v.direction != VitalDirection.NO_DATA
        }
        val history: List<Pair<LocalDate, Double>> = when (v.key) {
            "hrv" -> parsedDays.mapNotNull { (d, dm) -> dm.avgHrv?.let { d to it } }
            "rhr" -> parsedDays.mapNotNull { (d, dm) -> dm.restingHr?.toDouble()?.let { d to it } }
            "resp" -> parsedDays.mapNotNull { (d, dm) -> dm.respRateBpm?.let { d to it } }
            "spo2" -> {
                val merged = LinkedHashMap<LocalDate, Double>()
                for ((d, dm) in parsedDays) {
                    val vPct = GooseSpo2Data.resolveDaySpo2(dm.day, dm, hcSpo2ByDay).spo2Pct
                    if (vPct != null && vPct.isFinite()) merged[d] = vPct
                }
                for ((dayIso, hcVal) in hcSpo2ByDay) {
                    val d = com.noop.core.runCatchingCancellable { LocalDate.parse(dayIso) }.getOrNull() ?: continue
                    if (hcVal.isFinite() && hcVal in 50.0..100.0 && d !in merged) merged[d] = hcVal
                }
                merged.entries.sortedBy { it.key }.map { it.key to it.value }
            }
            "skin" -> {
                val leadsAbsolute = v.value?.let { VitalBands.isAbsoluteSkinTemp(it) } == true
                parsedDays.mapNotNull { (d, dm) ->
                    val raw = if (leadsAbsolute) {
                        dm.skinTempC ?: dm.skinTempDevC?.takeIf { VitalBands.isAbsoluteSkinTemp(it) }
                    } else {
                        dm.skinTempDevC
                    }
                    raw?.let { d to it }
                }
            }
            else -> emptyList()
        }
        Triple(metric, history, targetDay to (v.value to allowPlot))
    }
    val evaluated = VitalBandsBridge.evaluateBulletsViaCore(requests)
    return LinkedHashMap<String, VitalBandsBridge.VitalBulletBounds?>(vitals.size).apply {
        vitals.forEachIndexed { idx, v -> put(v.key, evaluated.getOrNull(idx)) }
    }
}

internal enum class VitalDisplayStatusTone {
    POSITIVE,
    WARNING,
    NEUTRAL,
}

internal data class HealthMonitorVitalDisplayModel(
    val title: String,
    val valueText: String,
    val formattedDelta: String?,
    val captionLine: String,
    val statusLabel: String,
    val statusTone: VitalDisplayStatusTone,
    val isCaveatWarning: Boolean,
    val accessibilityDescription: String,
)

/**
 * Pure presentation resolver for Health Monitor rows enforcing the 5-state [Spo2HonestyGuard]
 * across visible value text, delta text, status label, and TalkBack accessibility output so an
 * uncalibrated or suppressed SpO2 % NEVER leaks into UI or screen-reader copy.
 */
internal fun resolveHealthMonitorVitalDisplay(
    vital: Vital,
    captionOverride: String?,
    spo2State: Spo2HonestyGuard.Spo2NightState,
): HealthMonitorVitalDisplayModel {
    val title = GooseLogic.formatVitalTitle(vital.label)
    val baseCaption = captionOverride
        ?: GooseLogic.normalizeVitalRangeCaption(vital.rangeCaption)
        ?: vital.missingCaption

    val isSpo2 = vital.key == "spo2"
    val allowSpo2Numeric = !isSpo2 || VitalBandsBridge.allowSpo2Plot(
        isEstimate = vital.isEstimate,
        isNoData = vital.direction == VitalDirection.NO_DATA,
        state = spo2State,
    )

    if (!allowSpo2Numeric) {
        val statusLabel = when (spo2State) {
            Spo2HonestyGuard.Spo2NightState.TOGGLE_OFF -> "Off"
            else -> "No data"
        }
        return HealthMonitorVitalDisplayModel(
            title = title,
            valueText = "—",
            formattedDelta = null,
            captionLine = baseCaption,
            statusLabel = statusLabel,
            statusTone = VitalDisplayStatusTone.NEUTRAL,
            isCaveatWarning = false,
            accessibilityDescription = "$title: $baseCaption",
        )
    }

    val (statusLabel, statusTone) = when {
        vital.isEstimate && vital.value != null -> "Estimate" to VitalDisplayStatusTone.NEUTRAL
        vital.direction == VitalDirection.FAVORABLE -> "Favorable" to VitalDisplayStatusTone.POSITIVE
        vital.direction == VitalDirection.IN_RANGE -> "In range" to VitalDisplayStatusTone.POSITIVE
        vital.direction == VitalDirection.ADVERSE -> "Outside" to VitalDisplayStatusTone.WARNING
        else -> "No data" to VitalDisplayStatusTone.NEUTRAL
    }

    val hasReading = vital.direction != VitalDirection.NO_DATA || vital.value != null
    val captionLine = buildString {
        if (!vital.secondary.isNullOrBlank() && vital.direction != VitalDirection.NO_DATA) {
            append(vital.secondary.replace("Δ°", "°"))
            append(" · ")
        }
        append(baseCaption)
        if (!vital.caveat.isNullOrBlank() && hasReading) {
            append(" · ")
            append(vital.caveat)
        }
    }
    val formattedDelta = GooseLogic.formatVitalDelta(vital.deltaText, vital.unit)
    val valueText = GooseLogic.formatVitalValue(vital.formattedValue)
    val a11y = if (hasReading && valueText != "—") {
        listOfNotNull("$title: $valueText", vital.asOfLabel, captionLine, statusLabel).joinToString(", ")
    } else {
        "$title: $baseCaption"
    }

    return HealthMonitorVitalDisplayModel(
        title = title,
        valueText = valueText,
        formattedDelta = formattedDelta,
        captionLine = captionLine,
        statusLabel = statusLabel,
        statusTone = statusTone,
        isCaveatWarning = !vital.caveat.isNullOrBlank() && hasReading,
        accessibilityDescription = a11y,
    )
}

/** What the Health Monitor prints for SpO₂: a reading, or an honest `Unavailable (—)` that is never green. */
internal data class HealthMonitorSpo2Readout(val available: Boolean, val valueText: String, val signal: com.noop.ui.designsystem.Signal)

internal const val SPO2_UNAVAILABLE_TEXT = "Unavailable (—)"

/**
 * The SpO₂ row's value. A night with no SpO₂ (a strap that never reported it, a suppressed estimate, a `0`) is
 * `Unavailable (—)` in a neutral tone: never `0%`, never a green in-range pass, and no baseline is invented for it.
 */
internal fun healthMonitorSpo2Readout(value: Double?, allowNumeric: Boolean, shownText: String): HealthMonitorSpo2Readout {
    val measured = value?.takeIf { it.isFinite() && it > 0.0 }
    return if (!allowNumeric || measured == null || shownText == "—" || shownText.isBlank()) {
        HealthMonitorSpo2Readout(false, SPO2_UNAVAILABLE_TEXT, com.noop.ui.designsystem.Signal.Neutral)
    } else {
        HealthMonitorSpo2Readout(true, shownText, com.noop.ui.designsystem.Signal.Recovery)
    }
}
