package com.noop.ui.sleep

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.noop.biohack.DoseEvent
import com.noop.core.CoreFood
import com.noop.data.WorkoutRow
import java.time.Instant
import java.time.ZoneId
import com.noop.ui.GooseSnapshotKeyInputs
import com.noop.ui.designsystem.WeekEntryPage
import com.noop.ui.biohack.formatConsumerDoseTitle
import com.noop.ui.today.GooseUnifiedDayProfileMath
import com.noop.ui.designsystem.GooseRecordRow
import com.noop.ui.designsystem.GooseSpacing
import com.noop.ui.designsystem.GooseType
import com.noop.ui.designsystem.rememberGooseDateFormats

sealed class SleepRecord(val instant: Long, val title: String) {
    class Dose(val entry: DoseEvent) : SleepRecord(entry.takenAtEpochSec, formatConsumerDoseTitle(entry))
    class Meal(meal: CoreFood.Meal) : SleepRecord(meal.start, GooseUnifiedDayProfileMath.formatMealKindLabel(meal.kind))
    class Workout(val entry: WorkoutRow) : SleepRecord(entry.startTs, entry.sport)
}

@Composable
internal fun rememberSleepRecords(night: com.noop.core.CoreRead.Night?, inputs: GooseSnapshotKeyInputs, workouts: List<WorkoutRow>): List<SleepRecord> {
    if (night == null) return emptyList()
    val context = LocalContext.current
    val reader = remember(night.startTs, night.endTs, inputs.readerScope, inputs.zoneId, inputs.biohackGeneration, inputs.foodRevision) {
        com.noop.data.loggedNightRecords(context, night.startTs, night.endTs, ZoneId.of(inputs.zoneId))
    }
    val logged = key(reader) { reader.collectAsStateWithLifecycle(initialValue = null).value }
    return remember(night.startTs, night.endTs, logged, workouts) {
        nightRecords(night.startTs, night.endTs, logged?.doses.orEmpty(), logged?.meals.orEmpty(), workouts)
    }
}

internal fun nightRecords(start: Long, end: Long, doses: List<DoseEvent>, meals: List<CoreFood.Meal>,
    workouts: List<WorkoutRow>): List<SleepRecord> = buildList {
    doses.filter { it.takenAtEpochSec in start until end }.mapTo(this, SleepRecord::Dose)
    meals.filter { it.start in start until end }.mapTo(this, SleepRecord::Meal)
    workouts.filter { it.startTs in start until end }.mapTo(this, SleepRecord::Workout)
}.sortedBy { it.instant }

/** The night's logged doses, meals and workouts in time order; a dose or a workout opens its page. */
@Composable
internal fun SleepRecordList(records: List<SleepRecord>, start: Long?, zone: ZoneId,
    onDose: (String, Long) -> Unit, onWorkout: (WorkoutRow) -> Unit,
) {
    val dates = rememberGooseDateFormats()
    Column(Modifier.padding(horizontal = GooseSpacing.PageEdge)) {
        if (records.isEmpty()) Text("No records in this night", style = GooseType.Body)
        for (record in WeekEntryPage(records, start, "Records")) {
            val open: (() -> Unit)? = when (record) {
                is SleepRecord.Dose -> ({ onDose(record.entry.id, Instant.ofEpochSecond(record.instant).atZone(zone).toLocalDate().toEpochDay()) })
                is SleepRecord.Workout -> ({ onWorkout(record.entry) })
                is SleepRecord.Meal -> null
            }
            GooseRecordRow(title = record.title, timeText = dates.time(record.instant, zone), showChevron = open != null, onClick = open)
        }
    }
}
