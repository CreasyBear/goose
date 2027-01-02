package com.noop.biohack

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

class JournalSentenceParserTest {

    private val date: LocalDate = LocalDate.of(2026, 11, 28)
    private val zone: ZoneId = ZoneId.of("UTC")
    private val bedtime2300: Long = date.atTime(23, 0).atZone(zone).toEpochSecond()

    /** Explicit fixed-answer stub for clause/parsing tests (late-caffeine PK decay math lives in Swift `CorePkTests`). */
    private val clearTestAssessor: (List<DoseEvent>, Long) -> CaffeineBedtimeAssessment = { doses, _ ->
        CaffeineBedtimeAssessment(
            residualMgAtBedtime = 0.0,
            totalDailyMg = doses.filter { !it.doseUnknown }.sumOf { it.doseMg },
            riskTier = CaffeineRiskTier.LOW,
            hoursSinceLastDose = null,
            summary = "stub clear",
        )
    }

    private fun starterCatalog(magnesiumNumeric: Boolean = false): List<JournalCatalogDescriptor> =
        JournalSentenceParser.STARTER_CANONICALS.map { canonical ->
            if (magnesiumNumeric && canonical == JournalSentenceParser.CANONICAL_MAGNESIUM) {
                JournalCatalogDescriptor(
                    canonical = canonical,
                    displayName = "Magnesium",
                    isNumeric = true,
                    unit = "mg",
                )
            } else {
                JournalCatalogDescriptor(canonical = canonical)
            }
        }

    @Test
    fun workedExampleParsesCaffeinePharmacokineticsLateMealStressAndMagnesium() {
        val sentence = "2 coffees before noon, late dinner at 9:30, felt stressed after work, took 400mg magnesium"
        val draft = JournalSentenceParser.parse(
            sentence = sentence,
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )

        assertEquals(sentence, draft.rawSentence)
        assertTrue("Expected zero unmatched clauses, got ${draft.unmatchedClauses}", draft.unmatchedClauses.isEmpty())

        assertEquals(1, draft.caffeineDoses.size)
        val caf = draft.caffeineDoses.single()
        assertEquals(2, caf.count)
        assertEquals(100.0, caf.doseMgEach, 1e-6)
        assertEquals(200.0, caf.totalMg, 1e-6)
        assertEquals(LocalTime.of(11, 0), Instant.ofEpochSecond(caf.inferredEpochSec).atZone(zone).toLocalTime())

        val lateCaf = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
        assertFalse("Pre-cutoff morning caffeine with clear bedtime assessment must mark late caffeine NO", lateCaf.answeredYes)

        // Late meal: 21:30 -> 1.5h before 23:00 -> LATE_MEAL confounder -> YES
        assertNotNull(draft.mealTiming)
        assertEquals(LocalTime.of(21, 30), Instant.ofEpochSecond(draft.mealTiming!!.inferredEpochSec).atZone(zone).toLocalTime())
        assertEquals(MealTimingClass.LATE_MEAL, draft.mealTiming!!.classification)
        assertTrue(draft.mealTiming!!.countsAsConfounder)

        val lateMeal = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }
        assertTrue(lateMeal.answeredYes)

        // Stressed: YES with "after work" snippet
        val stressed = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_STRESSED }
        assertTrue(stressed.answeredYes)
        assertEquals("after work", stressed.noteSnippet)

        // Magnesium: YES with 400mg preserved in notes when bool, and numericValue when numeric
        val magBool = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_MAGNESIUM }
        assertTrue(magBool.answeredYes)
        assertNull(magBool.numericValue)
        assertEquals("400mg", magBool.noteSnippet)

        val numericDraft = JournalSentenceParser.parse(
            sentence = sentence,
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(magnesiumNumeric = true),
            caffeineAssessor = clearTestAssessor,
        )
        val magNum = numericDraft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_MAGNESIUM }
        assertTrue(magNum.answeredYes)
        assertEquals(400.0, magNum.numericValue!!, 1e-6)
    }

    @Test
    fun scopedNegationDoesNotBleedAcrossClauses() {
        val draft = JournalSentenceParser.parse(
            sentence = "no alcohol, 2 coffees before noon, didn't view a screen in bed, used sauna",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )

        val alcohol = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL }
        assertFalse("no alcohol -> NO", alcohol.answeredYes)

        assertEquals(1, draft.caffeineDoses.size)
        assertEquals(200.0, draft.caffeineDoses.single().totalMg, 1e-6)

        val screen = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_SCREEN_IN_BED }
        assertFalse("didn't view a screen in bed -> NO", screen.answeredYes)

        val sauna = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_SAUNA }
        assertTrue("used sauna must not be negated by prior clause", sauna.answeredYes)
    }

    @Test
    fun lateEspressoAndWineTriggerLateCaffeineAndAlcoholYes() {
        val draft = JournalSentenceParser.parse(
            sentence = "espresso at 4:30pm and 2 glasses of wine, scrolled in bed",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )

        assertEquals(1, draft.caffeineDoses.size)
        val dose = draft.caffeineDoses.single()
        assertEquals(75.0, dose.doseMgEach, 1e-6)
        assertEquals(LocalTime.of(16, 30), Instant.ofEpochSecond(dose.inferredEpochSec).atZone(zone).toLocalTime())

        val lateCaf = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
        assertTrue("Espresso at 16:30 (>= 14:00) must mark late caffeine YES", lateCaf.answeredYes)

        val alcohol = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL }
        assertTrue(alcohol.answeredYes)
        assertTrue(alcohol.noteSnippet!!.contains("2 drinks"))

        val screen = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_SCREEN_IN_BED }
        assertTrue(screen.answeredYes)
    }

    @Test
    fun highMorningCaffeineExceeding50MgFromAssessorStillFlagsLateCaffeineYes() {
        var capturedDoses: List<DoseEvent>? = null
        var capturedBedtime: Long? = null
        val highResidualAssessor: (List<DoseEvent>, Long) -> CaffeineBedtimeAssessment = { doses, bedtime ->
            capturedDoses = doses
            capturedBedtime = bedtime
            CaffeineBedtimeAssessment(
                residualMgAtBedtime = 66.1,
                totalDailyMg = doses.sumOf { it.doseMg },
                riskTier = CaffeineRiskTier.MODERATE,
                hoursSinceLastDose = 12.0,
                summary = "66 mg residual at bedtime",
            )
        }
        val draft = JournalSentenceParser.parse(
            sentence = "300mg caffeine before noon",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = highResidualAssessor,
        )
        assertEquals(bedtime2300, capturedBedtime)
        assertEquals(300.0, capturedDoses?.single()?.doseMg ?: 0.0, 1e-6)
        assertEquals(1, draft.caffeineDoses.size)
        assertEquals(300.0, draft.caffeineDoses.single().totalMg, 1e-6)
        val lateCaf = draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }
        assertTrue("Assessor residual >= 50 mg must flag late caffeine YES", lateCaf.answeredYes)
    }

    @Test
    fun cleanRecoveryDayResolvesAllProtectiveBehaviorsAsExpected() {
        val draft = JournalSentenceParser.parse(
            sentence = "sober, no caffeine, early dinner at 6.30 pm, felt calm, took magnesium, read before bed",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )

        assertTrue(draft.caffeineDoses.isEmpty())
        assertFalse(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL }.answeredYes)
        assertFalse(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes)
        assertFalse(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }.answeredYes)
        assertFalse(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_STRESSED }.answeredYes)
        assertTrue(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_MAGNESIUM }.answeredYes)
        assertTrue(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_READ_BEFORE_BED }.answeredYes)

        assertNotNull(draft.mealTiming)
        assertEquals(LocalTime.of(18, 30), Instant.ofEpochSecond(draft.mealTiming!!.inferredEpochSec).atZone(zone).toLocalTime())
        assertEquals(MealTimingClass.OPTIMAL_FASTED, draft.mealTiming!!.classification)
        assertFalse(draft.mealTiming!!.countsAsConfounder)
    }

    @Test
    fun customCatalogAliasesNumericDosesAndColdPlungeGuardWorkCleanly() {
        val catalog = starterCatalog() + listOf(
            JournalCatalogDescriptor(
                canonical = "Did you take creatine?",
                displayName = "Creatine",
                aliases = listOf("creatine monohydrate"),
                isNumeric = true,
                unit = "g",
            ),
            JournalCatalogDescriptor(
                canonical = "Cold plunge",
                displayName = "Cold plunge",
                aliases = listOf("ice bath", "cold exposure"),
                isNumeric = false,
            ),
        )

        val draft = JournalSentenceParser.parse(
            sentence = "5g creatine monohydrate, ice bath in the morning, cold plunge skipped? no just ice bath",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = catalog,
            caffeineAssessor = clearTestAssessor,
        )

        val creatine = draft.journalProposals.single { it.canonical == "Did you take creatine?" }
        assertTrue(creatine.answeredYes)
        assertEquals(5.0, creatine.numericValue!!, 1e-6)

        val plunge = draft.journalProposals.single { it.canonical == "Cold plunge" }
        assertTrue(plunge.answeredYes)

        // Critical guard: "cold plunge" must NEVER falsely trigger "Did you feel sick or ill?"
        assertTrue(draft.journalProposals.none { it.canonical == JournalSentenceParser.CANONICAL_SICK })
    }

    @Test
    fun beverageDefaultsAndBeforeBedCueAreAccurate() {
        val draft = JournalSentenceParser.parse(
            sentence = "matcha in the morning, energy drink at 13:30, snack before bed",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )

        assertEquals(2, draft.caffeineDoses.size)
        assertEquals(50.0, draft.caffeineDoses[0].doseMgEach, 1e-6)
        assertEquals(LocalTime.of(8, 30), Instant.ofEpochSecond(draft.caffeineDoses[0].inferredEpochSec).atZone(zone).toLocalTime())
        assertEquals(160.0, draft.caffeineDoses[1].doseMgEach, 1e-6)
        assertEquals(LocalTime.of(13, 30), Instant.ofEpochSecond(draft.caffeineDoses[1].inferredEpochSec).atZone(zone).toLocalTime())

        // Snack before bed -> plannedBedtime - 45m = 22:15 -> LATE_MEAL
        assertNotNull(draft.mealTiming)
        assertEquals(bedtime2300 - 45L * 60L, draft.mealTiming!!.inferredEpochSec)
        assertEquals(MealTimingClass.LATE_MEAL, draft.mealTiming!!.classification)
        assertTrue(draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }.answeredYes)
        // Energy drink must NOT trigger alcohol
        assertTrue(draft.journalProposals.none { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL })
    }

    @Test
    fun unmatchedClausesPreservedCleanlyAndEmptyInputReturnsEmptyDraft() {
        val emptyDraft = JournalSentenceParser.parse(
            sentence = "   \n\t  ",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertTrue(emptyDraft.journalProposals.isEmpty())
        assertTrue(emptyDraft.caffeineDoses.isEmpty())
        assertNull(emptyDraft.mealTiming)
        assertTrue(emptyDraft.unmatchedClauses.isEmpty())

        val partialDraft = JournalSentenceParser.parse(
            sentence = "great sailing session on the harbor, took magnesium, stretched hamstrings",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertEquals(1, partialDraft.journalProposals.size)
        assertEquals(JournalSentenceParser.CANONICAL_MAGNESIUM, partialDraft.journalProposals.single().canonical)
        assertEquals(
            listOf("great sailing session on the harbor", "stretched hamstrings"),
            partialDraft.unmatchedClauses,
        )
    }

    @Test
    fun dottedMeridiemTokensParseExactAmPmWithoutLeakingM() {
        val lateCoffee = JournalSentenceParser.parse(
            sentence = "coffee at 9 p.m.",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertTrue("Expected zero unmatched clauses, got ${lateCoffee.unmatchedClauses}", lateCoffee.unmatchedClauses.isEmpty())
        assertEquals(1, lateCoffee.caffeineDoses.size)
        assertEquals(
            LocalTime.of(21, 0),
            Instant.ofEpochSecond(lateCoffee.caffeineDoses.single().inferredEpochSec).atZone(zone).toLocalTime(),
        )
        assertTrue(
            "coffee at 9 p.m. must flag late caffeine YES",
            lateCoffee.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )

        val lateDinner = JournalSentenceParser.parse(
            sentence = "late dinner at 9:30 p.m.",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertTrue("Expected zero unmatched clauses, got ${lateDinner.unmatchedClauses}", lateDinner.unmatchedClauses.isEmpty())
        assertNotNull(lateDinner.mealTiming)
        assertEquals(
            LocalTime.of(21, 30),
            Instant.ofEpochSecond(lateDinner.mealTiming!!.inferredEpochSec).atZone(zone).toLocalTime(),
        )
        assertEquals(MealTimingClass.LATE_MEAL, lateDinner.mealTiming!!.classification)
        assertTrue(
            lateDinner.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }.answeredYes,
        )

        val morningMeal = JournalSentenceParser.parse(
            sentence = "meal at 11 a.m.",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertTrue("Expected zero unmatched clauses, got ${morningMeal.unmatchedClauses}", morningMeal.unmatchedClauses.isEmpty())
        assertNotNull(morningMeal.mealTiming)
        assertEquals(
            LocalTime.of(11, 0),
            Instant.ofEpochSecond(morningMeal.mealTiming!!.inferredEpochSec).atZone(zone).toLocalTime(),
        )
        assertEquals(MealTimingClass.OPTIMAL_FASTED, morningMeal.mealTiming!!.classification)
        assertFalse(
            "meal at 11 a.m. must mark late meal NO",
            morningMeal.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }.answeredYes,
        )
    }

    @Test
    fun timelessMealClausesStayUnmatchedAndZeroMgCaffeineDoesNotEmitDose() {
        val timelessMeal = JournalSentenceParser.parse(
            sentence = "ate sushi with friends, took magnesium",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertNull(timelessMeal.mealTiming)
        assertTrue(timelessMeal.journalProposals.none { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL })
        assertEquals(listOf("ate sushi with friends"), timelessMeal.unmatchedClauses)

        val zeroCaf = JournalSentenceParser.parse(
            sentence = "0mg caffeine",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertTrue("0mg caffeine must not emit a 0.0 mg dose", zeroCaf.caffeineDoses.isEmpty())
        assertFalse(
            zeroCaf.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )

        val multiModifier = JournalSentenceParser.parse(
            sentence = "2 large iced coffees before noon, couple of beers",
            date = date,
            zone = zone,
            plannedBedtimeEpochSec = bedtime2300,
            catalog = starterCatalog(),
            caffeineAssessor = clearTestAssessor,
        )
        assertEquals(2, multiModifier.caffeineDoses.single().count)
        val alc = multiModifier.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL }
        assertTrue(alc.answeredYes)
        assertTrue(alc.noteSnippet!!.contains("2 drinks"))
    }

    /** With no bedtime logged or planned, only the words say that a meal or a coffee was late, and an hour nobody said is marked as a guess. */
    @Test
    fun withoutABedtimeNothingIsWorkedOutFromOne() {
        fun parse(sentence: String, bedtime: Long? = null) =
            JournalSentenceParser.parse(sentence, date, zone, bedtime, starterCatalog(), clearTestAssessor)
        val dinner = parse("dinner at 9:30pm").mealTiming!!
        assertNull(dinner.classification)
        assertFalse(dinner.countsAsConfounder)
        assertTrue(parse("dinner before bed").mealTiming!!.countsAsConfounder)

        assertTrue(parse("coffee before bed").caffeineDoses.single().timeIsGuess)
        val planned = parse("coffee before bed", date.atTime(22, 0).atZone(zone).toEpochSecond()).caffeineDoses.single()
        assertFalse(planned.timeIsGuess)
        assertEquals(LocalTime.of(21, 15), Instant.ofEpochSecond(planned.inferredEpochSec).atZone(zone).toLocalTime())
    }
}
