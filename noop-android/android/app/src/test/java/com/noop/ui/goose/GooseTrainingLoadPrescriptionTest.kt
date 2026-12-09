package com.noop.ui.goose

import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import com.noop.core.CoreTrainingLoad
import com.noop.core.CoreTrainingReports
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

class GooseTrainingLoadPrescriptionTest {

    private fun lane(
        sevenDayTotal: Double = 100.0,
        workingSets: Int = 12,
        percent: Double? = 4.0,
        band: String? = "usual",
        guardState: String? = "none",
        measuredCount: Int = 4,
    ) = CoreTrainingLoad.Lane(
        sevenDayTotal = sevenDayTotal,
        sevenDayWorkingSets = workingSets,
        percent = percent,
        band = band,
        guardState = guardState,
        daysBelowUsual = 0,
        readingDay = "2026-10-28",
        maturity = "personal",
        isLowerBound = false,
        monotony = 1.1,
        strain = 110.0,
        weekOverWeek = 0.04,
        measuredCount = measuredCount,
        possibleCount = measuredCount,
        usualLow = 85.0,
        usualHigh = 120.0,
    )

    private fun loadOutput(
        strength: CoreTrainingLoad.Lane = lane(sevenDayTotal = 9.6, workingSets = 12, percent = 2.0, band = "usual"),
        cardio: CoreTrainingLoad.Lane = lane(sevenDayTotal = 320.0, workingSets = 0, percent = 5.0, band = "usual"),
        session: CoreTrainingLoad.Lane = lane(sevenDayTotal = 0.0, workingSets = 0, percent = null, band = null),
        statementKind: String = "aligned",
        strengthVerdict: CoreTrainingLoad.Verdict? = CoreTrainingLoad.Verdict("status", "productive"),
        cardioVerdict: CoreTrainingLoad.Verdict? = CoreTrainingLoad.Verdict("status", "maintaining"),
        recoveryState: String = "holding",
        strainedNights: Int = 0,
        nightsRead: Int = 7,
        flagging: List<String> = emptyList(),
        strengthRoom: CoreTrainingLoad.Room? = CoreTrainingLoad.Room(3.2, 6.4),
        cardioRoom: CoreTrainingLoad.Room? = CoreTrainingLoad.Room(85.0, 160.0),
        strengthSettles: String? = null,
        cardioSettles: String? = null,
        rising: Int = 3,
        unclear: Int = 1,
        falling: Int = 0,
    ) = CoreTrainingLoad.Output(
        strength = strength,
        cardio = cardio,
        session = session,
        ratios = emptyList(),
        history = listOf(
            CoreTrainingLoad.Week("2026-09-07", "usual", "usual"),
            CoreTrainingLoad.Week("2026-09-14", "higher", "usual"),
        ),
        strengthVerdict = strengthVerdict,
        cardioVerdict = cardioVerdict,
        statement = CoreTrainingLoad.Statement(statementKind, null, strengthVerdict, null, null, null, null),
        recoveryState = recoveryState,
        strainedNights = strainedNights,
        nightsRead = nightsRead,
        recoveryNights = 7,
        flaggingOnLatestNight = flagging,
        readOnLatestNight = listOf("hrv", "rhr", "respRate"),
        strengthAdaptation = "improving",
        cardioAdaptation = "improving",
        strengthRoom = strengthRoom,
        cardioRoom = cardioRoom,
        strengthSettles = strengthSettles,
        cardioSettles = cardioSettles,
        sustainedLanes = null,
        sustainedWeeks = null,
        rising = rising,
        unclear = unclear,
        falling = falling,
        vo2Primary = CoreTrainingLoad.Reading("2026-10-28", 51.4, "nes"),
        vo2Line = emptyList(),
        vo2Apple = null,
        evidence = "vo2max",
        evidenceSource = "whoop",
        evidenceSport = "Running",
        evidenceSessions = 6,
        provisionalBand = null,
        cardioMeasured = true,
        appleSource = "apple-health",
        trustedShare = 0.6,
    )

    @Test
    fun prescriptionMatrixCoversAllSevenRecoveryAndDualLaneCells() {
        val refDate = LocalDate.of(2026, 10, 28) // Wednesday

        // 1. TARGET LOCKED when dayStrain sits inside optimal target band and not overreaching
        val locked = GooseTrainingPrescriptionEngine.compute(
            charge = 78.0,
            dayStrain0To21 = 15.4,
            trainingLoad = loadOutput(),
            freshMuscles = listOf("Chest", "Shoulders"),
            referenceDate = refDate,
        )
        assertEquals(PrescriptionTone.OPTIMAL_LOCKED, locked.tone)
        assertTrue(locked.kicker.startsWith("TARGET LOCKED"))
        assertTrue(locked.headline.contains("15.4"))

        // 2. High recovery + balanced lanes -> PRIMED · OPTIMAL 14.0–18.0 naming freshest region
        val primed = GooseTrainingPrescriptionEngine.compute(
            charge = 82.0,
            dayStrain0To21 = 4.2,
            trainingLoad = loadOutput(),
            freshMuscles = listOf("Push", "Chest"),
            referenceDate = refDate,
        )
        assertEquals(PrescriptionTone.PRIMED, primed.tone)
        assertEquals("PRIMED · OPTIMAL 14.0–18.0", primed.kicker)
        assertTrue(primed.adjustment.contains("Push"))

        // 3. High recovery + strength elevated + cardio usual -> PRIMED · AEROBIC BIAS 14.0–18.0
        val aerobicBias = GooseTrainingPrescriptionEngine.compute(
            charge = 74.0,
            dayStrain0To21 = 3.0,
            trainingLoad = loadOutput(
                strength = lane(sevenDayTotal = 14.0, workingSets = 18, percent = 31.0, band = "higher"),
                cardio = lane(sevenDayTotal = 240.0, workingSets = 0, percent = -10.0, band = "usual"),
            ),
            freshMuscles = listOf("Upper Back"),
            recoveringMuscles = listOf("Quads", "Glutes"),
            referenceDate = refDate,
        )
        assertEquals("PRIMED · AEROBIC BIAS 14.0–18.0", aerobicBias.kicker)
        assertTrue(aerobicBias.headline.contains("+31%"))
        assertTrue(aerobicBias.adjustment.contains("Quads"))

        // 4. Medium recovery + split load -> SPLIT LOAD · OPTIMAL 10.0–14.0
        val split = GooseTrainingPrescriptionEngine.compute(
            charge = 52.0,
            dayStrain0To21 = 5.8,
            trainingLoad = loadOutput(
                strength = lane(sevenDayTotal = 14.4, workingSets = 18, percent = 31.0, band = "higher"),
                cardio = lane(sevenDayTotal = 210.0, workingSets = 0, percent = -18.0, band = "below"),
                statementKind = "split",
            ),
            recoveringMuscles = listOf("Quads"),
            referenceDate = refDate,
        )
        assertEquals("SPLIT LOAD · OPTIMAL 10.0–14.0", split.kicker)
        assertTrue(split.headline.contains("−18%") || split.headline.contains("-18%"))
        assertTrue(split.headline.contains("+31%"))

        // 5. Medium recovery + balanced -> STEADY · OPTIMAL 10.0–14.0
        val steady = GooseTrainingPrescriptionEngine.compute(
            charge = 55.0,
            dayStrain0To21 = 6.0,
            trainingLoad = loadOutput(),
            freshMuscles = listOf("Lats"),
            referenceDate = refDate,
        )
        assertEquals("STEADY · OPTIMAL 10.0–14.0", steady.kicker)
        assertTrue(steady.adjustment.contains("Lats"))

        // 6. Strained recovery + muchHigher lane -> OVERREACHING · KEEP < 9.9 with settle day
        val overreaching = GooseTrainingPrescriptionEngine.compute(
            charge = 42.0,
            dayStrain0To21 = 4.0,
            trainingLoad = loadOutput(
                strength = lane(sevenDayTotal = 18.0, workingSets = 24, percent = 52.0, band = "muchHigher"),
                strengthVerdict = CoreTrainingLoad.Verdict("status", "overreaching"),
                recoveryState = "strained",
                strainedNights = 3,
                flagging = listOf("hrv", "rhr"),
                strengthSettles = "2026-10-29", // Thursday
            ),
            referenceDate = refDate,
        )
        assertEquals("OVERREACHING · KEEP < 9.9", overreaching.kicker)
        assertEquals(9.9, overreaching.targetMax, 0.01)
        assertTrue(overreaching.headline.contains("HRV"))
        assertTrue(overreaching.adjustment.contains("Thu"))

        // 7. Low recovery + normal load -> RESTORATIVE · KEEP < 9.9
        val restorative = GooseTrainingPrescriptionEngine.compute(
            charge = 26.0,
            dayStrain0To21 = 2.1,
            trainingLoad = loadOutput(),
            referenceDate = refDate,
        )
        assertEquals(PrescriptionTone.RESTORATIVE, restorative.tone)
        assertEquals("RESTORATIVE · KEEP < 9.9", restorative.kicker)
        assertTrue(restorative.headline.contains("26%"))
    }

    @Test
    fun dualLaneMapperFormatsHeadroomSettleDatesAndHonestUnloggedStrength() {
        val refDate = LocalDate.of(2026, 10, 28) // Wednesday

        // Balanced with headroom
        val mapped = GooseDualLaneLoadMapper.map(
            load = loadOutput(),
            referenceDate = refDate,
        )
        assertEquals("PRODUCTIVE", mapped.trailingVerdict)
        assertTrue(mapped.cardioLane.guidanceLine.contains("+85 load"))
        assertNotNull(mapped.muscularLane)
        assertTrue(mapped.muscularLane!!.guidanceLine.contains("hard sets"))
        assertEquals(3, mapped.adaptationCells.size)
        assertEquals("3 ↑ · 1 → · 0 ↓", mapped.adaptationCells[1].value)
        assertEquals("7/7 holding", mapped.adaptationCells[2].value)

        // Elevated cardio with settle date
        val elevatedCardio = GooseDualLaneLoadMapper.map(
            load = loadOutput(
                cardio = lane(sevenDayTotal = 520.0, workingSets = 0, percent = 48.0, band = "muchHigher"),
                cardioRoom = CoreTrainingLoad.Room(0.0, 0.0),
                cardioSettles = "2026-10-30", // Friday
            ),
            referenceDate = refDate,
        )
        assertTrue(elevatedCardio.cardioLane.guidanceLine.contains("Fri"))

        // Unlogged strength with zero sets NEVER claims detraining; falls back to Session RPE if present
        val withSessionRpe = GooseDualLaneLoadMapper.map(
            load = loadOutput(
                strength = lane(sevenDayTotal = 0.0, workingSets = 0, percent = null, band = null, guardState = "tooFewSessions", measuredCount = 0),
                session = lane(sevenDayTotal = 420.0, workingSets = 0, percent = null, band = null),
                strengthVerdict = null,
            ),
            strengthReport = null,
            referenceDate = refDate,
        )
        assertNull(withSessionRpe.muscularLane)
        assertNotNull(withSessionRpe.sessionRpeFallback)
        assertTrue(withSessionRpe.sessionRpeFallback!!.title.contains("420 AU"))

        // Unlogged strength with zero Session RPE shows quiet CSV / RPE hint, never "Detraining"
        val completelyUnlogged = GooseDualLaneLoadMapper.map(
            load = loadOutput(
                strength = lane(sevenDayTotal = 0.0, workingSets = 0, percent = null, band = null, guardState = "tooFewSessions", measuredCount = 0),
                session = lane(sevenDayTotal = 0.0, workingSets = 0, percent = null, band = null),
                strengthVerdict = null,
            ),
            strengthReport = null,
            referenceDate = refDate,
        )
        assertNull(completelyUnlogged.muscularLane)
        assertNull(completelyUnlogged.sessionRpeFallback)
        assertNotNull(completelyUnlogged.unloggedStrengthHint)
        assertFalse(completelyUnlogged.unloggedStrengthHint!!.contains("detrain", ignoreCase = true))

        // Null CoreTrainingLoad gracefully degrades to CALIBRATING
        val nullLoad = GooseDualLaneLoadMapper.map(load = null, referenceDate = refDate)
        assertEquals("CALIBRATING", nullLoad.trailingVerdict)
    }

    @Test
    fun r2_m2_historicalStrainScreenContextWithholdsLiveOverreachingLoadAndMuscleStrip() {
        val today = LocalDate.of(2026, 10, 28)
        val pastDay = LocalDate.of(2026, 10, 21)
        val liveOverreaching = loadOutput(
            strength = lane(sevenDayTotal = 18.0, workingSets = 24, percent = 52.0, band = "muchHigher"),
            strengthVerdict = CoreTrainingLoad.Verdict("status", "overreaching"),
            recoveryState = "strained",
            strainedNights = 3,
            flagging = listOf("hrv"),
            strengthSettles = "2026-10-30",
        )

        // Viewing a past high-recovery day (Charge 84%, Strain 15.2) while overreaching TODAY:
        // must preserve the historical 14.0–18.0 TARGET LOCKED band and suppress live Dual-Lane / Muscle strip!
        val historicalCtx = resolveStrainScreenTrainingContext(
            selectedDate = pastDay,
            todayDate = today,
            charge = 84.0,
            dayStrain0To21 = 15.2,
            trainingLoad = liveOverreaching,
            strengthReport = null,
            trainingSnapshot = null,
            nowEpochSec = 1792627200L,
            zone = java.time.ZoneOffset.UTC,
        )
        assertFalse(historicalCtx.isLiveToday)
        assertEquals(PrescriptionTone.OPTIMAL_LOCKED, historicalCtx.prescription.tone)
        assertEquals(14.0, historicalCtx.prescription.targetMin, 0.01)
        assertEquals(18.0, historicalCtx.prescription.targetMax, 0.01)
        assertNull(historicalCtx.dualLaneModel)
        assertNull(historicalCtx.muscleSummary)

        // Viewing TODAY with the same live overreaching state applies the live safety override & renders Dual-Lane
        val todayCtx = resolveStrainScreenTrainingContext(
            selectedDate = today,
            todayDate = today,
            charge = 42.0,
            dayStrain0To21 = 4.0,
            trainingLoad = liveOverreaching,
            strengthReport = null,
            trainingSnapshot = null,
            nowEpochSec = 1793232000L,
            zone = java.time.ZoneOffset.UTC,
        )
        assertTrue(todayCtx.isLiveToday)
        assertEquals("OVERREACHING · KEEP < 9.9", todayCtx.prescription.kicker)
        assertNotNull(todayCtx.dualLaneModel)
        assertNotNull(todayCtx.muscleSummary)
    }
}
