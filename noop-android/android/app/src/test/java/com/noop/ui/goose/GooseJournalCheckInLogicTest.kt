package com.noop.ui.goose


import com.noop.ui.JournalImpactItemUi
import com.noop.ui.JournalImpactUiReducer
import com.noop.ui.displayName
import com.noop.ui.biohack.*
import android.app.Application
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingProposal
import com.noop.data.JournalEntry
import com.noop.prefs.NoopPrefs
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalAnswer
import com.noop.ui.JournalCatalogItem
import com.noop.ui.JournalKind
import com.noop.ui.normJournalKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import com.noop.ui.today.buildJournalCatalogAliasIndex
import com.noop.ui.today.mapJournalAnswersById

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseJournalCheckInLogicTest {

    private fun ranked(
        canonical: String,
        displayName: String,
        outcome: String,
        delta: Double,
        excludesZero: Boolean,
        fdrSignificant: Boolean,
    ): JournalImpactItemUi.ImpactRanked = JournalImpactItemUi.ImpactRanked(
        canonical = canonical,
        displayName = displayName,
        outcome = outcome,
        effectDelta = delta,
        ciLow = if (excludesZero) delta - 1.0 else -2.0,
        ciHigh = if (excludesZero) delta + 1.0 else 2.0,
        excludesZero = excludesZero,
        fdrSignificant = fdrSignificant,
        nYes = 18,
        nNo = 24,
        lagLabel = "next morning",
        isPositiveForOutcome = JournalImpactUiReducer.isPositiveFavorable(outcome, delta),
    )

    private fun building(
        canonical: String,
        displayName: String,
        outcome: String,
        minGroupCount: Int,
    ): JournalImpactItemUi.ImpactBuilding = JournalImpactItemUi.ImpactBuilding(
        canonical = canonical,
        displayName = displayName,
        outcome = outcome,
        minGroupCount = minGroupCount,
        target = 10,
    )

    @Test
    fun partitionJournalImpactTiersSeparatesVerifiedNoClearAndBuildingInDeterministicOrder() {
        val items = listOf(
            ranked("mag", "Magnesium", "HRV (ms)", +6.4, excludesZero = true, fdrSignificant = true),
            ranked("alc", "Alcohol", "Recovery %", -11.2, excludesZero = true, fdrSignificant = true),
            ranked("caf", "Late caffeine", "Sleep (min)", -9.5, excludesZero = true, fdrSignificant = false),
            ranked("str", "Stressed", "Resting HR", +0.4, excludesZero = false, fdrSignificant = false),
            ranked("weird", "Odd edge", "HRV (ms)", +3.0, excludesZero = false, fdrSignificant = true),
            building("sauna", "Sauna", "HRV (ms)", minGroupCount = 4),
            building("read", "Read before bed", "Sleep (min)", minGroupCount = 9),
            building("screen", "Screen in bed", "Recovery %", minGroupCount = 7),
        )

        val all = partitionJournalImpactTiers(items, JournalImpactOutcomeFilter.ALL)

        // Tier 1: only fdrSignificant && excludesZero, sorted by abs(effectDelta) descending
        assertEquals(listOf("Alcohol", "Magnesium"), all.verifiedSignals.map { it.displayName })

        // Tier 2: ranked rows failing either FDR or zero-exclusion
        assertEquals(listOf("Late caffeine", "Odd edge", "Stressed"), all.noClearEffect.map { it.displayName })

        // Tier 3: building 1..9 sorted closest-to-10 first
        assertEquals(listOf(9, 7, 4), all.building.map { it.minGroupCount })
        assertEquals(listOf("Read before bed", "Screen in bed", "Sauna"), all.building.map { it.displayName })
    }

    @Test
    fun outcomeFilterMatchesAllFourBiometricOutcomesCleanly() {
        val items = listOf(
            ranked("a", "Magnesium", "HRV (ms)", +6.4, excludesZero = true, fdrSignificant = true),
            ranked("b", "Alcohol", "Resting HR", +3.2, excludesZero = true, fdrSignificant = true),
            ranked("c", "Late meal", "Sleep (min)", -22.0, excludesZero = true, fdrSignificant = true),
            ranked("d", "Sauna", "Recovery %", +5.5, excludesZero = true, fdrSignificant = true),
            building("e", "Read before bed", "HRV (ms)", 8),
            building("f", "Screen in bed", "Sleep (min)", 6),
        )

        val hrv = partitionJournalImpactTiers(items, JournalImpactOutcomeFilter.HRV)
        assertEquals(listOf("Magnesium"), hrv.verifiedSignals.map { it.displayName })
        assertEquals(listOf("Read before bed"), hrv.building.map { it.displayName })

        val rhr = partitionJournalImpactTiers(items, JournalImpactOutcomeFilter.RHR)
        assertEquals(listOf("Alcohol"), rhr.verifiedSignals.map { it.displayName })
        assertTrue(rhr.building.isEmpty())

        val sleep = partitionJournalImpactTiers(items, JournalImpactOutcomeFilter.SLEEP)
        assertEquals(listOf("Late meal"), sleep.verifiedSignals.map { it.displayName })
        assertEquals(listOf("Screen in bed"), sleep.building.map { it.displayName })

        val recovery = partitionJournalImpactTiers(items, JournalImpactOutcomeFilter.RECOVERY)
        assertEquals(listOf("Sauna"), recovery.verifiedSignals.map { it.displayName })
        assertTrue(recovery.building.isEmpty())
    }

    @Test
    fun formatBehaviorPillLabelTrimsTrailingQuestionMarksAndUsesMiddleDot() {
        assertEquals("Any alcohol · NO", formatJournalBehaviorPillLabel("Any alcohol?", "NO"))
        assertEquals("Caffeine after 4pm · YES", formatJournalBehaviorPillLabel("Caffeine after 4pm? ", "YES"))
        assertEquals("Magnesium · 400 mg", formatJournalBehaviorPillLabel("Magnesium", "400 mg"))
    }

    @Test
    fun formatImpactDeltaWithUnitEmitsExactOutcomeUnits() {
        assertEquals("+6.4 ms", formatImpactDeltaWithUnit("HRV (ms)", 6.4))
        assertEquals("-2.1 bpm", formatImpactDeltaWithUnit("Resting HR", -2.1))
        assertEquals("+18.0 min", formatImpactDeltaWithUnit("Sleep (min)", 18.0))
        assertEquals("-9.5%", formatImpactDeltaWithUnit("Recovery %", -9.5))
    }

    @Test
    fun dailyNoteIsExcludedFromCatalogAndLoggedCountsAndExtractedCleanly() {
        val catalog = listOf(
            JournalCatalogItem("Did you take magnesium?", displayName = "Magnesium"),
            JournalCatalogItem("Did you drink any alcohol?", displayName = "Alcohol"),
            JournalCatalogItem(DAILY_NOTE_CANONICAL),
            JournalCatalogItem("  DAILY\u00a0 note \n"),
        )
        val filtered = filterStructuredJournalCatalog(catalog)
        assertEquals(2, filtered.size)
        assertTrue(filtered.none { it.canonical.contains("note", ignoreCase = true) })

        val answersById = mapOf(
            normJournalKey("Did you take magnesium?") to JournalAnswer(true),
            normJournalKey(DAILY_NOTE_CANONICAL) to JournalAnswer(true),
        )
        assertEquals(1, countLoggedBehaviorsExcludingDailyNote(catalog, answersById))

        val entries = listOf(
            JournalEntry(JOURNAL_DEVICE_ID, "2026-11-28", "Did you take magnesium?", true),
            JournalEntry(JOURNAL_DEVICE_ID, "2026-11-28", DAILY_NOTE_CANONICAL, true, notes = "2 coffees before noon, magnesium"),
        )
        assertEquals("2 coffees before noon, magnesium", extractDailyNoteText(entries))
        assertNull(extractDailyNoteText(listOf(JournalEntry(JOURNAL_DEVICE_ID, "2026-11-28", DAILY_NOTE_CANONICAL, true, notes = "   "))))
    }

    @Test
    fun mergeRefinedProposalsTagsCoachOriginAndPreservesExistingLocalRows() {
        val localMag = EditableJournalProposal(
            proposal = JournalProposal(
                canonical = "Did you take magnesium?",
                displayName = "Magnesium",
                answeredYes = true,
                sourceClause = "took magnesium",
                origin = JournalProposalOrigin.LOCAL,
            ),
            answeredYes = true,
        )
        val coachSauna = JournalProposal(
            canonical = "Did you use a sauna?",
            displayName = "Sauna",
            answeredYes = true,
            sourceClause = "heat session",
            origin = JournalProposalOrigin.LOCAL,
        )
        val merged = mergeRefinedProposals(listOf(localMag), listOf(coachSauna))
        assertEquals(2, merged.size)
        assertEquals(JournalProposalOrigin.LOCAL, merged[0].proposal.origin)
        assertEquals(JournalProposalOrigin.COACH, merged[1].proposal.origin)
        assertEquals("Did you use a sauna?", merged[1].proposal.canonical)
    }

    /** R5-07 (H5): the N-of-1 Lab needs no gate; More always opens it, and the old key only rides in backups. */
    @Test
    fun theLabIsUngatedAndTheRetiredKeyOnlyRestores() {
        val main = listOf("src/main/java/com/noop", "app/src/main/java/com/noop").map { java.io.File(it) }.first { it.isDirectory }
        val sources = main.walkTopDown().filter { it.extension == "kt" }.associate { it.relativeTo(main).path to it.readText() }
        assertEquals(setOf("prefs/NoopPrefs.kt", "data/BackupSettings.kt"), sources.filterValues { "KEY_STRUCTURED_EXPERIMENTS" in it }.keys)
        assertTrue(sources.getValue("ui/device/SettingsProfile.kt").contains("Triple(\"N-of-1 Lab\", labSubtitle(live.trial), onOpenLab)"))
        assertFalse(sources.getValue("ui/device/DiagnosticsSystem.kt").contains("Structured experiments"))
    }

    @Test
    fun catalogDescriptorMapsNumericUnitAndAliasesCleanly() {
        val item = JournalCatalogItem(
            canonical = "Did you take creatine?",
            displayName = "Creatine",
            kind = JournalKind.Numeric("g"),
            aliases = listOf("creatine monohydrate"),
        )
        val desc = item.toParserDescriptor()
        assertEquals("Did you take creatine?", desc.canonical)
        assertEquals("Creatine", desc.displayName)
        assertTrue(desc.isNumeric)
        assertEquals("g", desc.unit)
        assertEquals(listOf("creatine monohydrate"), desc.aliases)
    }

    @Test
    fun confirmPayloadSuppressesRemovedOrNoMealTimingClearsNumericOnNoAndDisablesEmptySave() {
        val lateMealRow = EditableJournalProposal(
            proposal = JournalProposal(
                canonical = JournalSentenceParser.CANONICAL_LATE_MEAL,
                displayName = "Late meal",
                answeredYes = true,
                sourceClause = "late dinner 9:30",
            ),
            answeredYes = false,
            removed = false,
        )
        val numericMagRow = EditableJournalProposal(
            proposal = JournalProposal(
                canonical = JournalSentenceParser.CANONICAL_MAGNESIUM,
                displayName = "Magnesium",
                answeredYes = true,
                numericValue = 400.0,
                sourceClause = "400mg magnesium",
            ),
            answeredYes = false,
            removed = false,
        )
        val draftCaf = listOf(CaffeineDoseProposal(2, 100.0, 1_700_000_000L, "Coffee"))
        val draftMeal = MealTimingProposal(1_700_030_000L, MealTimingClass.LATE_MEAL, countsAsConfounder = true)

        // 1. Flipping Late meal to NO suppresses mealTiming; flipping numeric Magnesium to NO clears numericValue; opting out caffeine drops doses
        val flipped = resolveConfirmedCheckInPayload(
            editableProposals = listOf(lateMealRow, numericMagRow),
            draftCaffeineDoses = draftCaf,
            includeCaffeineDoses = false,
            draftMealTiming = draftMeal,
            includeMealTiming = true,
            saveDailyNote = false,
        )
        assertNull("Flipping Late meal to NO must suppress MealTimingProposal", flipped.mealTiming)
        assertTrue("Opting out of caffeine must drop CaffeineDoseProposals", flipped.caffeineDoses.isEmpty())
        assertEquals(2, flipped.proposals.size)
        assertNull("Flipping numeric proposal to NO must clear numericValue", flipped.proposals[1].numericValue)
        assertFalse(flipped.proposals[1].answeredYes)

        // 2. Removing Late meal also suppresses mealTiming; keeping numeric YES preserves numericValue
        val removedMeal = resolveConfirmedCheckInPayload(
            editableProposals = listOf(
                lateMealRow.copy(answeredYes = true, removed = true),
                numericMagRow.copy(answeredYes = true),
            ),
            draftCaffeineDoses = draftCaf,
            includeCaffeineDoses = true,
            draftMealTiming = draftMeal,
            includeMealTiming = true,
            saveDailyNote = true,
        )
        assertNull("Removing Late meal must suppress MealTimingProposal", removedMeal.mealTiming)
        assertEquals(1, removedMeal.caffeineDoses.size)
        assertEquals(400.0, removedMeal.proposals.single().numericValue!!, 1e-6)

        // 3. Removing all behaviors, opting out timing, and disabling daily note disables Save Check-In
        val emptyPayload = resolveConfirmedCheckInPayload(
            editableProposals = listOf(lateMealRow.copy(removed = true), numericMagRow.copy(removed = true)),
            draftCaffeineDoses = draftCaf,
            includeCaffeineDoses = false,
            draftMealTiming = draftMeal,
            includeMealTiming = false,
            saveDailyNote = false,
        )
        assertFalse(emptyPayload.hasAnythingToSave("2 coffees, late dinner 9:30"))
        assertTrue(emptyPayload.copy(saveDailyNote = true).hasAnythingToSave("2 coffees, late dinner 9:30"))
        assertFalse(emptyPayload.copy(saveDailyNote = true).hasAnythingToSave("   "))
    }

    @Test
    fun confirmPayloadPreservesEarlyOptimalDinnerMealTimingWhileLateMealFlipStillSuppressesIt() {
        val earlyMealRow = EditableJournalProposal(
            proposal = JournalProposal(
                canonical = JournalSentenceParser.CANONICAL_LATE_MEAL,
                displayName = "Late meal",
                answeredYes = false,
                sourceClause = "early dinner at 6pm",
            ),
            answeredYes = false,
            removed = false,
        )
        val earlyMealTiming = MealTimingProposal(
            inferredEpochSec = 1_700_018_000L,
            classification = MealTimingClass.OPTIMAL_FASTED,
            countsAsConfounder = false,
        )

        // Early/OPTIMAL_FASTED dinner (proposal.answeredYes = false, countsAsConfounder = false) preserves lastMealEpochSec
        val earlyConfirmed = resolveConfirmedCheckInPayload(
            editableProposals = listOf(earlyMealRow),
            draftCaffeineDoses = emptyList(),
            includeCaffeineDoses = false,
            draftMealTiming = earlyMealTiming,
            includeMealTiming = true,
            saveDailyNote = true,
        )
        assertEquals(earlyMealTiming, earlyConfirmed.mealTiming)
        assertFalse(earlyConfirmed.proposals.single().answeredYes)

        // Removing the early meal row or opting out via PK preview still suppresses it
        val earlyRemoved = resolveConfirmedCheckInPayload(
            editableProposals = listOf(earlyMealRow.copy(removed = true)),
            draftCaffeineDoses = emptyList(),
            includeCaffeineDoses = false,
            draftMealTiming = earlyMealTiming,
            includeMealTiming = true,
            saveDailyNote = true,
        )
        assertNull(earlyRemoved.mealTiming)

        // Late meal flipped YES -> NO still suppresses mealTiming & LATE_MEAL confounder
        val lateMealFlipped = resolveConfirmedCheckInPayload(
            editableProposals = listOf(
                EditableJournalProposal(
                    proposal = JournalProposal(
                        canonical = JournalSentenceParser.CANONICAL_LATE_MEAL,
                        displayName = "Late meal",
                        answeredYes = true,
                        sourceClause = "late dinner at 9:30",
                    ),
                    answeredYes = false,
                    removed = false,
                ),
            ),
            draftCaffeineDoses = emptyList(),
            includeCaffeineDoses = false,
            draftMealTiming = MealTimingProposal(
                inferredEpochSec = 1_700_030_000L,
                classification = MealTimingClass.LATE_MEAL,
                countsAsConfounder = true,
            ),
            includeMealTiming = true,
            saveDailyNote = true,
        )
        assertNull(lateMealFlipped.mealTiming)
    }

    @Test
    fun coreJournalDistinctQuestionsQueriesDistinctSqlWithBoundedFallbackWindow() = kotlinx.coroutines.runBlocking {
        assertEquals(90L, com.noop.core.CoreJournal.CATALOG_FALLBACK_WINDOW_DAYS)

        // Empty sources short-circuit without hitting SQLite.
        assertEquals(emptyList<String>(), com.noop.core.CoreJournal.distinctQuestions(listOf(" ", ""), coreAvailable = true))

        // Unavailable core returns null cleanly so callers fall back to the bounded 90-day window.
        assertNull(com.noop.core.CoreJournal.distinctQuestions(listOf("my-whoop"), coreAvailable = false))

        var capturedSql: String? = null
        var capturedParams: Map<String, Any?>? = null
        val questions = com.noop.core.CoreJournal.distinctQuestions(
            deviceIds = listOf("whoop-1", "my-whoop", "whoop-1", " "),
            queryRunner = { sql, params ->
                capturedSql = sql
                capturedParams = params
                listOf("Did you take magnesium?", " ", "Did you take magnesium?", "Any alcohol?")
            },
            coreAvailable = true,
        )
        assertTrue(
            "Expected SELECT DISTINCT question query, got $capturedSql",
            capturedSql?.contains("SELECT DISTINCT question FROM journal WHERE deviceId IN (:ids)") == true,
        )
        assertEquals(listOf("whoop-1", "my-whoop"), capturedParams?.get("ids"))
        assertEquals(listOf("Did you take magnesium?", "Any alcohol?"), questions)
    }

    @Test
    fun aliasIndexMapsAnswersInLinearTimePreservingFirstMatchAndExcludingDailyNote() {
        val catalog = listOf(
            JournalCatalogItem(
                canonical = "Did you take magnesium?",
                displayName = "Magnesium",
                aliases = listOf("Magnesium supplement", "Shared alias"),
            ),
            JournalCatalogItem(
                canonical = "Any alcohol?",
                displayName = "Alcohol",
                aliases = listOf("Shared alias", "Drinks"),
            ),
        )
        val index = buildJournalCatalogAliasIndex(catalog)
        val mapped = mapJournalAnswersById(
            answers = mapOf(
                "Magnesium supplement" to JournalAnswer(yes = true),
                "Shared alias" to JournalAnswer(yes = false),
                "Drinks" to JournalAnswer(yes = true, numericValue = 2.0),
                "Daily note" to JournalAnswer(yes = true),
                "Custom uncataloged question" to JournalAnswer(yes = true),
            ),
            aliasIndex = index,
        )

        // First-match precedence preserved for shared alias; Daily note excluded; unknown kept normalized
        assertEquals(3, mapped.size)
        assertTrue(mapped.containsKey(normJournalKey("Did you take magnesium?")))
        assertEquals(2.0, mapped[normJournalKey("Any alcohol?")]?.numericValue)
        assertTrue(mapped.containsKey(normJournalKey("Custom uncataloged question")))
        assertFalse(mapped.containsKey(normJournalKey("Daily note")))
    }

    @Test fun checkInDoseSavedTwiceUpdatesAndSkipsARemovedDose() {
        val store = com.noop.biohack.InMemoryBiohackStore()
        val dose = com.noop.biohack.DoseEvent("journal_caf_d_1", "caffeine", "Coffee", 160.0, 1_796_268_060L, 5.0)
        store.saveCheckInDose(dose)
        store.saveCheckInDose(dose.copy(doseMg = 80.0))
        assertEquals(80.0, store.getDoseById(dose.id)!!.doseMg, 0.0)
        store.deleteDose(dose.id)
        store.saveCheckInDose(dose)
        assertNull(store.getDoseById(dose.id))
    }
}
