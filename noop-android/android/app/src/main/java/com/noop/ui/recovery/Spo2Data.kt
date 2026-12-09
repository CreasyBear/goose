package com.noop.ui.recovery

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.noop.core.CoreReaderState
import com.noop.core.CoreStoredInputs
import com.noop.core.runCatchingCancellable
import com.noop.data.DailyMetric
import com.noop.ui.AppViewModel
import com.noop.ui.HealthVitalsLogic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.util.Locale

/**
 * Lifecycle-safe Health Connect SpO2 loader and epistemic provenance resolver (`Workstream B`).
 */
object GooseSpo2Data {

    const val HC_DEVICE_ID: String = "health-connect"
    const val SPO2_KEY: String = "spo2"
    private const val MIN_VALID_PCT: Double = 50.0
    private const val MAX_VALID_PCT: Double = 100.0

    sealed interface ResolvedDaySpo2 {
        val spo2Pct: Double?
        val badge: String?
        val provenance: HealthVitalsLogic.Provenance?
        val sleepFactorCaption: String
        val metricDrilldownTag: String?

        data class CalibratedStrap(override val spo2Pct: Double) : ResolvedDaySpo2 {
            override val badge: String = "CAL"
            override val provenance: HealthVitalsLogic.Provenance = HealthVitalsLogic.Provenance.CAL
            override val sleepFactorCaption: String = "CALIBRATED"
            override val metricDrilldownTag: String = "CALIBRATED"
        }

        data class HealthConnect(
            override val spo2Pct: Double,
            val ageDays: Int = 0,
        ) : ResolvedDaySpo2 {
            override val badge: String = "HC"
            override val provenance: HealthVitalsLogic.Provenance = HealthVitalsLogic.Provenance.HC
            override val sleepFactorCaption: String =
                if (ageDays > 0) "HEALTH CONNECT · ${ageDays}D AGO" else "HEALTH CONNECT"
            override val metricDrilldownTag: String = "HEALTH CONNECT"
        }

        data class WhoopCsv(
            override val spo2Pct: Double,
            val ageDays: Int = 0,
        ) : ResolvedDaySpo2 {
            override val badge: String = "CSV"
            override val provenance: HealthVitalsLogic.Provenance = HealthVitalsLogic.Provenance.CSV
            override val sleepFactorCaption: String =
                if (ageDays > 0) "IMPORTED · ${ageDays}D AGO" else "IMPORTED"
            override val metricDrilldownTag: String = "IMPORTED"
        }

        data object Absent : ResolvedDaySpo2 {
            override val spo2Pct: Double? = null
            override val badge: String? = null
            override val provenance: HealthVitalsLogic.Provenance? = null
            override val sleepFactorCaption: String = "NO SPO2 SOURCE"
            override val metricDrilldownTag: String? = null
        }

        fun formattedValue(decimals: Int = 1): String =
            spo2Pct?.let { String.format(Locale.US, "%.${decimals}f%%", it) } ?: "—"
    }

    /** Pure single-day SpO2 source resolver with strict calibrated > Health Connect > Imported > Absent precedence. */
    fun resolveDaySpo2(
        dayIso: String,
        dailyRow: DailyMetric?,
        hcSpo2ByDay: Map<String, Double>,
    ): ResolvedDaySpo2 {
        val strapCalibrated = dailyRow
            ?.takeIf { it.deviceId.endsWith("-noop") }
            ?.spo2Pct
            ?.takeIf { it.isFinite() && it in MIN_VALID_PCT..MAX_VALID_PCT }
        if (strapCalibrated != null) {
            return ResolvedDaySpo2.CalibratedStrap(strapCalibrated)
        }

        val hcVal = hcSpo2ByDay[dayIso]
            ?.takeIf { it.isFinite() && it in MIN_VALID_PCT..MAX_VALID_PCT }
        if (hcVal != null) {
            return ResolvedDaySpo2.HealthConnect(hcVal, ageDays = 0)
        }

        val csvVal = dailyRow
            ?.takeIf { !it.deviceId.endsWith("-noop") }
            ?.spo2Pct
            ?.takeIf { it.isFinite() && it in MIN_VALID_PCT..MAX_VALID_PCT }
        if (csvVal != null) {
            return ResolvedDaySpo2.WhoopCsv(csvVal, ageDays = 0)
        }

        return ResolvedDaySpo2.Absent
    }

    /**
     * The Sleep night's SpO2: this night's value, else the freshest imported value from up to [maxAgeDays]
     * earlier, carrying its age so the caption can say "Imported · 3d". A calibrated strap value never carries.
     */
    fun resolveNightSpo2(
        date: LocalDate,
        rows: List<DailyMetric>,
        hcSpo2ByDay: Map<String, Double>,
        maxAgeDays: Int = 7,
    ): ResolvedDaySpo2 {
        for (age in 0..maxAgeDays) {
            val key = date.minusDays(age.toLong()).toString()
            when (val r = resolveDaySpo2(key, rows.firstOrNull { it.day == key }, hcSpo2ByDay)) {
                ResolvedDaySpo2.Absent -> Unit
                is ResolvedDaySpo2.CalibratedStrap -> if (age == 0) return r
                is ResolvedDaySpo2.HealthConnect -> return r.copy(ageDays = age)
                is ResolvedDaySpo2.WhoopCsv -> return r.copy(ageDays = age)
            }
        }
        return ResolvedDaySpo2.Absent
    }

    suspend fun loadHealthConnectSpo2ByDay(
        viewModel: AppViewModel,
        fromIso: String,
        toIso: String,
    ): Map<String, Double> = withContext(Dispatchers.IO) {
        val rows = runCatchingCancellable {
            viewModel.repo.metricSeries(HC_DEVICE_ID, SPO2_KEY, fromIso, toIso)
        }.getOrNull().orEmpty().ifEmpty {
            if (CoreStoredInputs.owns(HC_DEVICE_ID)) {
                runCatchingCancellable {
                    CoreStoredInputs.metricSeries(HC_DEVICE_ID, SPO2_KEY, fromIso, toIso)
                }.getOrNull().orEmpty()
            } else {
                emptyList()
            }
        }
        val out = LinkedHashMap<String, Double>(rows.size)
        for (row in rows) {
            if (row.value.isFinite() && row.value in MIN_VALID_PCT..MAX_VALID_PCT) {
                out[row.day] = row.value
            }
        }
        out
    }
}

internal data class Spo2WindowCacheState(
    val loadedFrom: LocalDate? = null,
    val loadedTo: LocalDate? = null,
    val loadedRevision: Long = Long.MIN_VALUE,
    val map: Map<String, Double> = emptyMap(),
) {
    fun covers(
        anchorDate: LocalDate,
        requiredBaselineDays: Long = 35L,
        coreRevision: Long,
    ): Boolean {
        val from = loadedFrom ?: return false
        val to = loadedTo ?: return false
        if (loadedRevision != coreRevision) return false
        val neededFrom = anchorDate.minusDays(requiredBaselineDays.coerceAtLeast(1L))
        return !neededFrom.isBefore(from) && !anchorDate.isAfter(to)
    }

    fun nextFetchBounds(
        anchorDate: LocalDate,
        lookbackDays: Long = 90L,
        forwardBufferDays: Long = 14L,
    ): Pair<LocalDate, LocalDate> {
        val fromDate = anchorDate.minusDays(lookbackDays.coerceAtLeast(1L))
        val toDate = anchorDate.plusDays(forwardBufferDays.coerceAtLeast(0L))
        return fromDate to toDate
    }

    fun commitLoaded(
        fetchFrom: LocalDate,
        fetchTo: LocalDate,
        coreRevision: Long,
        freshMap: Map<String, Double>,
    ): Spo2WindowCacheState {
        return if (loadedRevision == coreRevision && loadedFrom != null && loadedTo != null) {
            val merged = LinkedHashMap<String, Double>(map.size + freshMap.size)
            merged.putAll(map)
            merged.putAll(freshMap)
            Spo2WindowCacheState(
                loadedFrom = minOf(loadedFrom, fetchFrom),
                loadedTo = maxOf(loadedTo, fetchTo),
                loadedRevision = coreRevision,
                map = merged,
            )
        } else {
            Spo2WindowCacheState(
                loadedFrom = fetchFrom,
                loadedTo = fetchTo,
                loadedRevision = coreRevision,
                map = freshMap,
            )
        }
    }
}

@Composable
internal fun rememberHealthConnectSpo2ByDay(
    viewModel: AppViewModel,
    anchorDate: LocalDate,
    lookbackDays: Long = 90L,
): Map<String, Double> {
    val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()
    var cacheState by remember(viewModel) { mutableStateOf(Spo2WindowCacheState()) }

    LaunchedEffect(anchorDate, lookbackDays, coreRevision) {
        val requiredBaseline = minOf(35L, lookbackDays.coerceAtLeast(1L))
        if (cacheState.covers(anchorDate, requiredBaseline, coreRevision)) {
            return@LaunchedEffect
        }
        val (fromDate, toDate) = cacheState.nextFetchBounds(anchorDate, lookbackDays)
        val fresh = GooseSpo2Data.loadHealthConnectSpo2ByDay(
            viewModel = viewModel,
            fromIso = fromDate.toString(),
            toIso = toDate.toString(),
        )
        cacheState = cacheState.commitLoaded(
            fetchFrom = fromDate,
            fetchTo = toDate,
            coreRevision = coreRevision,
            freshMap = fresh,
        )
    }
    return cacheState.map
}
