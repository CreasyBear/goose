package com.noop.ui.strain

import java.time.ZoneId
import com.noop.core.CoreTraining
import com.noop.core.CoreTrainingLoad
import com.noop.core.CoreTrainingReports
import java.time.LocalDate

internal data class StrainScreenTrainingContext(
    val isLiveToday: Boolean,
    val prescription: DailyLoadPrescription,
    val dualLaneModel: DualLaneLoadUiModel?,
    val muscleSummary: MuscleFreshnessSummary?,
)

internal fun resolveStrainScreenTrainingContext(
    selectedDate: LocalDate,
    todayDate: LocalDate,
    charge: Double?,
    dayStrain0To21: Double?,
    trainingLoad: CoreTrainingLoad.Output?,
    strengthReport: CoreTrainingReports.Strength?,
    trainingSnapshot: CoreTraining.Snapshot?,
    nowEpochSec: Long,
    zone: java.time.ZoneId,
): StrainScreenTrainingContext {
    val isLiveToday = selectedDate == todayDate
    val liveMuscle = if (isLiveToday) {
        MuscleFreshnessResolver.resolve(
            strengthReport = strengthReport,
            snapshot = trainingSnapshot,
            nowEpochSec = nowEpochSec,
            zone = zone,
        )
    } else {
        null
    }
    val prescription = GooseTrainingPrescriptionEngine.compute(
        charge = charge,
        dayStrain0To21 = dayStrain0To21,
        trainingLoad = if (isLiveToday) trainingLoad else null,
        freshMuscles = liveMuscle?.freshDisplayNames.orEmpty(),
        recoveringMuscles = liveMuscle?.recoveringDisplayNames.orEmpty(),
        referenceDate = selectedDate,
    )
    val dualLane = if (isLiveToday) {
        GooseDualLaneLoadMapper.map(
            load = trainingLoad,
            strengthReport = strengthReport,
            snapshot = trainingSnapshot,
            referenceDate = selectedDate,
        )
    } else {
        null
    }
    return StrainScreenTrainingContext(
        isLiveToday = isLiveToday,
        prescription = prescription,
        dualLaneModel = dualLane,
        muscleSummary = liveMuscle,
    )
}
