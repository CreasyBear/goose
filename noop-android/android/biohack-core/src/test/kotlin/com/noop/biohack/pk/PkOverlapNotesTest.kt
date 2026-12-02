package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PkOverlapNotesTest {

    private val baseEpoch = 1_764_547_200L // 2026-12-01 00:00:00 UTC

    @Test
    fun glp1ActiveDuringOralDoseEmitsGastricEmptyingTimingNote() {
        val tirz = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            compoundName = PkCompoundCatalog.TIRZEPATIDE_SC.name,
            route = Route.SUBCUTANEOUS,
            takenAtEpochSec = baseEpoch - 48L * 3_600L,
            activeStartEpochSec = baseEpoch,
            activeEndEpochSec = baseEpoch + 24L * 3_600L,
        )
        val caffeine = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            compoundName = PkCompoundCatalog.CAFFEINE.name,
            route = Route.ORAL,
            takenAtEpochSec = baseEpoch + 8L * 3_600L,
            activeStartEpochSec = baseEpoch + 8L * 3_600L,
            activeEndEpochSec = baseEpoch + 18L * 3_600L,
        )

        val notes = PkOverlapNotes.findOverlaps(listOf(tirz, caffeine))
        assertEquals(1, notes.size)
        val note = notes.single()
        assertEquals(PkOverlapNoteKind.GLP1_ORAL_ABSORPTION_TIMING, note.kind)
        assertEquals("GLP-1 peak window delays gastric emptying (oral absorption timing)", note.headline)
        assertTrue(note.compoundIds.containsAll(listOf("tirzepatide_sc", "caffeine")))
        assertTrue(note.citation.contains("FDA DailyMed"))
    }

    @Test
    fun twoActiveStimulantsWithinSixHoursOfBedtimeEmitsPreSleepOverlapNote() {
        val bedtime = baseEpoch + 23L * 3_600L // 23:00
        val caffeine = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            compoundName = PkCompoundCatalog.CAFFEINE.name,
            route = Route.ORAL,
            takenAtEpochSec = baseEpoch + 16L * 3_600L,
            activeStartEpochSec = baseEpoch + 16L * 3_600L,
            activeEndEpochSec = baseEpoch + 22L * 3_600L,
        )
        val nicotine = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.NICOTINE_BUCCAL.id,
            compoundName = PkCompoundCatalog.NICOTINE_BUCCAL.name,
            route = Route.BUCCAL,
            takenAtEpochSec = baseEpoch + 18L * 3_600L,
            activeStartEpochSec = baseEpoch + 18L * 3_600L,
            activeEndEpochSec = baseEpoch + 21L * 3_600L,
        )

        val notes = PkOverlapNotes.findOverlaps(listOf(caffeine, nicotine), bedtimeEpochSec = bedtime)
        assertEquals(1, notes.size)
        val note = notes.single()
        assertEquals(PkOverlapNoteKind.MULTIPLE_STIMULANTS_PRE_SLEEP, note.kind)
        assertEquals("Multiple active stimulants near sleep window", note.headline)
        assertTrue(note.compoundIds.containsAll(listOf("caffeine", "nicotine_buccal")))

        // Cleared well before the 6h pre-sleep window -> no pre-sleep stimulant note
        val earlyCaff = caffeine.copy(
            takenAtEpochSec = baseEpoch + 6L * 3_600L,
            activeStartEpochSec = baseEpoch + 6L * 3_600L,
            activeEndEpochSec = baseEpoch + 14L * 3_600L,
        )
        val earlyNic = nicotine.copy(
            takenAtEpochSec = baseEpoch + 8L * 3_600L,
            activeStartEpochSec = baseEpoch + 8L * 3_600L,
            activeEndEpochSec = baseEpoch + 12L * 3_600L,
        )
        val earlyNotes = PkOverlapNotes.findOverlaps(listOf(earlyCaff, earlyNic), bedtimeEpochSec = bedtime)
        assertTrue(earlyNotes.isEmpty())
    }

    @Test
    fun ethanolOverlappingCnsActiveCompoundEmitsFactualLabelNoteAndNonOverlappingReturnsEmpty() {
        val ethanol = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.ETHANOL.id,
            compoundName = PkCompoundCatalog.ETHANOL.name,
            route = Route.ORAL,
            takenAtEpochSec = baseEpoch + 20L * 3_600L,
            activeStartEpochSec = baseEpoch + 20L * 3_600L,
            activeEndEpochSec = baseEpoch + 25L * 3_600L,
        )
        val caffeineOverlap = PkActiveCompoundWindow(
            compoundId = PkCompoundCatalog.CAFFEINE.id,
            compoundName = PkCompoundCatalog.CAFFEINE.name,
            route = Route.ORAL,
            takenAtEpochSec = baseEpoch + 16L * 3_600L,
            activeStartEpochSec = baseEpoch + 16L * 3_600L,
            activeEndEpochSec = baseEpoch + 23L * 3_600L,
        )

        val notes = PkOverlapNotes.findOverlaps(listOf(ethanol, caffeineOverlap))
        assertEquals(1, notes.size)
        val note = notes.single()
        assertEquals(PkOverlapNoteKind.ETHANOL_CNS_ACTIVE_OVERLAP, note.kind)
        assertTrue(note.headline.contains("Alcohol"))
        assertTrue(note.headline.contains("Caffeine"))
        assertEquals(baseEpoch + 20L * 3_600L, note.overlapStartEpochSec)
        assertEquals(baseEpoch + 23L * 3_600L, note.overlapEndEpochSec)

        // Ensure strictly observational language (zero prescriptive / medical advice words)
        val combinedText = "${note.headline} ${note.detail} ${PkOverlapNotes.OBSERVATIONAL_FOOTER}".lowercase()
        val forbiddenAdvice = listOf("avoid", "do not take", "consult your doctor", "dangerous", "safe to drive", "tripsit")
        for (phrase in forbiddenAdvice) {
            assertFalse("Found forbidden prescriptive phrase '$phrase' in overlap note", combinedText.contains(phrase))
        }

        // Disjoint windows produce zero overlap notes
        val morningCaffeine = caffeineOverlap.copy(
            takenAtEpochSec = baseEpoch + 7L * 3_600L,
            activeStartEpochSec = baseEpoch + 7L * 3_600L,
            activeEndEpochSec = baseEpoch + 15L * 3_600L,
        )
        assertTrue(PkOverlapNotes.findOverlaps(listOf(ethanol, morningCaffeine)).isEmpty())
    }
}
