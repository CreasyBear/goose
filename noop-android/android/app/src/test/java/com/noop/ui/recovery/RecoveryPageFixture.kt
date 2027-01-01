package com.noop.ui.recovery

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeReason
import com.noop.analytics.ChargeReasonDetail
import com.noop.biohack.format.GooseMissing
import com.noop.core.CoreChargeDrivers
import com.noop.core.CoreRead
import com.noop.core.CoreUsualRange
import com.noop.ui.designsystem.components.GooseShown
import com.noop.ui.today.GooseCalibrationStatus
import com.noop.ui.trends.GooseBaselines
import java.time.LocalDate
import java.time.ZoneId

/** One synthetic day of the Recovery page, as the core would answer for it. */
internal object RecoveryPageFixture {
    val date: LocalDate = LocalDate.of(2026, 12, 22)
    val zone: ZoneId = ZoneId.of("Australia/Perth")

    /** The last is the page's own day. */
    val week = listOf<Double?>(67.0, 71.0, 66.0, 67.0, 72.0, 76.0, 82.0)

    fun row(charge: Double?, settled: Boolean = true, on: LocalDate = date) = CoreRead.Day(
        day = on.toString(), charge = charge, effort = null, rest = 96.0, sleepMinutes = 460.0, deepMinutes = null, remMinutes = null,
        lightMinutes = null, efficiency = null, restingHr = 53, hrv = 91.0, respRate = 14.5, spo2 = 97.0, skinTempDev = -0.2, steps = null,
        chargeConfidence = "solid", chargeBaselineNights = 28, sleepSettled = settled, chargeSource = charge?.let { "strap" },
        recoveryBand = charge?.let { if (it >= 67) "green" else if (it >= 34) "yellow" else "red" },
    )

    fun reason(why: ChargeReason, on: LocalDate = date, detail: ChargeReasonDetail? = null) = ChargeProvenance(
        day = on.toString(), state = "stored", modelVersion = null, modelOrdinal = null, constantsFingerprint = null, scoreRaw = null,
        preCapRaw = null, displayInt = null, band = null, reason = why.wire, reasonCode = why.storageCode, reasonDetail = detail,
        confidence = "none", confidenceCode = 0, lowCausesMask = 0, lowCauses = emptyList(), flagsMask = 0, flags = emptyList(),
        compositeZ = null, anchorDay = null, hrvEpochDay = null, recoveryEpochDay = null, evidence = ChargeEvidence.EMPTY,
        terms = emptyList(), challengers = null, recalSnapshot = null,
    )

    fun day(scores: List<Double?> = week, settled: Boolean = true, nights: Int = 28, leftOut: Set<String> = emptySet()): RecoveryDay {
        val points = scores.mapIndexedNotNull { index, score ->
            val on = date.minusDays((scores.lastIndex - index).toLong())
            score?.let { on to CoreRead.Point(on.toString(), it, source = "strap") }
        }.toMap()
        val before = points.filterKeys { it != date && it.toString() !in leftOut }.values.map { it.value }
        return RecoveryDay(
            date = date, row = row(scores.last(), settled), calibration = GooseCalibrationStatus(nights, 0), scores = points, leftOut = leftOut,
            weekBefore = GooseBaselines.CoreMean(before.takeIf { it.size >= 4 }?.average(), needed = 4),
            spans = RecoveryDay.RANGES.associateWith {
                RecoverySpan(GooseBaselines.CoreMean(72.0, needed = 4), averaged = points.size, importedBeside = 0, leftOut = leftOut.size)
            },
        )
    }

    val scoring = RecoveryScoring(
        drivers = CoreChargeDrivers.Output(
            confidence = "solid", baselineNights = 28, feverFlagged = false, skinTempDev = -0.2,
            drivers = listOf(CoreChargeDrivers.Driver("Heart rate variability", 16, "", "", ""), CoreChargeDrivers.Driver("Respiratory rate", -1, "", "", "")),
        ),
        usual = mapOf(
            RecoveryPart.Hrv to RecoveryScoring.Usual(CoreUsualRange.Range.Own(66.0, 86.0, 28), before = 79.0, earlier = listOf(80.0, 78.0)),
            RecoveryPart.RestingHeartRate to RecoveryScoring.Usual(CoreUsualRange.Range.Own(52.0, 57.0, 28), before = 54.0, earlier = emptyList()),
            RecoveryPart.Sleep to RecoveryScoring.Usual(null, before = 88.0, earlier = emptyList()),
            RecoveryPart.Breathing to RecoveryScoring.Usual(CoreUsualRange.Range.TooFew(2, 4), before = null, earlier = emptyList()),
            RecoveryPart.Skin to RecoveryScoring.Usual(CoreUsualRange.Range.Own(-0.2, 0.2, 28), before = null, earlier = emptyList()),
        ),
        sleepNeeded = 480.0,
        bloodOxygen = CoreUsualRange.Range.General(95.0, 100.0),
    )

    val emptyBoard = RecoveryBoard(moment = 1_800_000_000, isPlanned = false, rows = emptyList(), almostGone = emptyList(), withoutLevel = emptyList())

    fun page(
        read: RecoveryRead<RecoveryDay> = RecoveryRead.Done(day()),
        rest: RecoverySwitch = RecoverySwitch(isOn = false, change = {}),
        sick: RecoverySwitch = RecoverySwitch(isOn = false, change = {}),
        today: LocalDate = date,
        scoring: RecoveryScoring = this.scoring,
    ) = RecoveryPage(
        day = date, today = today, now = date.atTime(21, 0).atZone(zone).toEpochSecond(), zone = zone, read = read,
        scoring = RecoveryRead.Done(scoring), board = RecoveryRead.Done(emptyBoard), rest = rest, sick = sick, isMarkedUnwell = sick.isOn,
    )

    fun reasonOf(shown: GooseShown): GooseMissing? = (shown as? GooseShown.Missing)?.reason
}
