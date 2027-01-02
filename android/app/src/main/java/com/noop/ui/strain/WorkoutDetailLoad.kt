package com.noop.ui.strain

import android.content.Context
import com.noop.analytics.EffortScore
import com.noop.biohack.format.GooseFormatter
import com.noop.biohack.format.GooseValueSource
import com.noop.biohack.format.restingHeartRate
import com.noop.biohack.format.peakAndAverage
import com.noop.core.CoreHeartZones
import com.noop.core.CoreRead
import com.noop.core.CoreRecord
import com.noop.core.CoreWorkoutEffort
import com.noop.data.TrendsAndPhysiologyStore
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.domain.GooseLogic
import com.noop.domain.TimedDatum
import com.noop.domain.WorkoutEditing
import com.noop.domain.WorkoutSource
import com.noop.location.RoutePointStore
import com.noop.prefs.UnitSystem
import com.noop.ui.designsystem.components.GooseDayLineReading
import com.noop.ui.workoutBuckets
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId

/** What the page of one session asks of the core. The twin of `WorkoutRead` in `WorkoutScreen.swift`. */
internal data class WorkoutRead(
    val session: GooseSession,
    val heartRate: CoreRead.WorkoutHeartRate,
    /** Heart rate in stretches of 15 seconds or more, from the recording sources. */
    val beats: List<GooseDayLineReading> = emptyList(),
    val zones: CoreHeartZones.Zones? = null,
    /** Imported durations carry their own labels and never borrow reserve thresholds. */
    val zoneRows: List<GooseZoneRow> = emptyList(),
    /** Set when the session was scored with the resting heart rate of other nights. */
    val restingHeartRate: CoreRead.RestingHeartRate? = null,
    /** The fall in the minute after the end. Only for a session that was ended here with the strap on. */
    val recoveryBpm: Double? = null,
    val rating: Double? = null,
    /** The strain of its day, 0 to 21. */
    val dayStrain: Double? = null,
    /** The splits of the route it was recorded with, when there is one. */
    val splits: WorkoutSplitMath.Result? = null,
) {
    /** A stored average can stand even when no recording is on this phone. */
    val hasReadings: Boolean get() = heartRate.percent > 0

    /** Coverage rounds down. A long session can still have a few plotted readings. */
    val noReadingsNote: String?
        get() = if (hasReadings || beats.any { (it.value ?: 0.0) > 0.0 }) null
        else "No heart rate readings on this phone for this session."

    /** The reason is for the average. A saved peak or imported zones can stand on their own. */
    val heartRateNote: String?
        get() = when (heartRate.missing) {
            "no_readings" -> noReadingsNote?.let {
                if (heartRate.peakBpm == null) it else "No readings on this phone to calculate an average heart rate."
            } ?: "Not enough readings to calculate an average heart rate."
            "too_little_of_the_session" ->
                "Heart rate covers ${heartRate.percent}% of the minutes. An average needs ${heartRate.percentNeeded}%."
            else -> restingHeartRate?.let { GooseFormatter.restingHeartRate(it.bpm, it.nights) }
        }

    companion object {
        /** [wasEndedHere]: the strap was on when this phone ended it, so the core may look at the minute after. */
        suspend fun read(
            context: Context, row: WorkoutRow, day: LocalDate, wasEndedHere: Boolean, unit: UnitSystem, repo: WhoopRepository, strapId: String,
        ): WorkoutRead {
            CoreRead.open(context)
            if (!TrendsAndPhysiologyStore.isCoreAvailable) throw NotRead("open")
            val session = GooseSession(row, CoreRead.workoutEnergyResult(row).optionalOrNotRead("read.workoutEnergy"))
            val heartRate = CoreRead.workoutHeartRateResult(row).requireOrNotRead("read.workoutHeartRate")
            val scored = CoreWorkoutEffort.readWorkoutResult(
                context, row.startTs, row.endTs, row.source, row.deviceId, row.sport, isAuthoritativeCessation = wasEndedHere,
            ).optionalOrNotRead("read.workoutEffort")
            val zones = CoreHeartZones.forWorkoutResult(row.startTs).optionalOrNotRead("read.heartRateZones")
            val buckets = repo.workoutBuckets(row.startTs, row.endTs, row.source, row.deviceId, strapId)
            val rating = CoreRecord.ask("workout.readRating", JSONObject().put("startTs", row.startTs).put("sport", row.sport))
            val route = RoutePointStore.load(context, row.startTs, row.sport)
            return WorkoutRead(
                session = session, heartRate = heartRate, beats = buckets.map { GooseDayLineReading(it.bucket, it.avgBpm) }, zones = zones,
                zoneRows = session.zoneRows(scored?.effort, zones),
                restingHeartRate = scored?.restingHeartRate?.takeIf { it.source == "nightsAround" }, recoveryBpm = scored?.hrr60,
                rating = rating?.optDouble("rpe")?.takeIf(Double::isFinite),
                dayStrain = GooseLogic.effortToWhoopStrain(CoreRead.dayResult(day.toString()).optionalOrNotRead("read.day")?.effort),
                splits = WorkoutSplitMath.compute(
                    route, WorkoutSplitMath.unitMeters(unit), buckets.map { TimedDatum(it.bucket, it.avgBpm) }, GooseWorkoutHrMath.zoneModel(zones),
                )?.takeIf { it.splits.isNotEmpty() },
            )
        }
    }
}

internal fun GooseSession.zoneRows(effort: EffortScore.EffortResult?, zones: CoreHeartZones.Zones?): List<GooseZoneRow> {
    effort?.measuredSeconds(zones)?.let { return GooseZoneRow.all(it, zones) }
    if (isMeasuredHere) return emptyList()
    val imported = GooseWorkoutHrMath.importedZones(row.zonesJSON, minutes) ?: return emptyList()
    return GooseZoneRow.imported(imported, minutes)
}

internal fun WorkoutRead.heartRateCaption(zone: ZoneId): String? {
    val average = heartRate.averageBpm?.toDouble()
    val peak = heartRate.peakBpm?.toDouble()
    val at = heartRate.peakAt?.takeIf { it in session.row.startTs until session.row.endTs }
    if (peak == null || at == null) return GooseFormatter.peakAndAverage(peak, average)
    val peakWords = "Peak ${GooseFormatter.heartRate(peak).text} at ${GooseFormatter.time(at, zone)}"
    return if (average == null) peakWords else "$peakWords, average ${GooseFormatter.heartRate(average).text}"
}

/** Its heart rate and its strain are of this phone's strap, and no import brought them. */
internal val GooseSession.isMeasuredHere: Boolean
    get() = row.source.startsWith("native-training") || canBeChanged

/** Only a session that was typed, recorded or found here can be changed here. */
internal val GooseSession.canBeChanged: Boolean
    get() = row.source == "detected-confirmed" || WorkoutEditing.classify(row.source).let { it == WorkoutSource.MANUAL || it == WorkoutSource.DETECTED }

/** Whose session it is. One that the user typed and no strap measured is theirs. */
internal fun GooseSession.origin(hasHeartRate: Boolean): String = when {
    row.source == "detected-confirmed" -> GooseFormatter.source(GooseValueSource.Strap)
    row.source.equals("oura-api", ignoreCase = true) -> "From Oura"
    row.source.equals("hevy", ignoreCase = true) -> "From Hevy"
    else -> when (WorkoutEditing.classify(row.source)) {
        WorkoutSource.WHOOP -> GooseFormatter.source(GooseValueSource.WhoopImport)
        WorkoutSource.APPLE ->
            GooseFormatter.source(if (row.source.equals("health-connect", ignoreCase = true)) GooseValueSource.HealthConnect else GooseValueSource.AppleHealth)
        WorkoutSource.DETECTED -> GooseFormatter.source(GooseValueSource.Strap)
        WorkoutSource.MANUAL -> GooseFormatter.source(if (hasHeartRate) GooseValueSource.Strap else GooseValueSource.Edited)
        WorkoutSource.LIFTING, WorkoutSource.ACTIVITY_FILE -> "From a file"
    }
}
