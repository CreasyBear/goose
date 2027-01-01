package com.noop.ui.goose

import android.app.Application
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingClass
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.format.GooseStrapState
import com.noop.data.BackupSettingsBridge
import com.noop.data.EditableJournalProposal
import com.noop.data.GooseBackupPrefsCodec
import com.noop.data.JournalAnswer
import com.noop.data.JournalEntry
import com.noop.data.JournalImpactOutcomeFilter
import com.noop.data.ReducedBehaviourImpact
import com.noop.data.buildJournalCatalogAliasIndex
import com.noop.data.countLoggedBehaviorsExcludingDailyNote
import com.noop.data.extractDailyNoteText
import com.noop.data.filterStructuredJournalCatalog
import com.noop.data.formatImpactDeltaWithUnit
import com.noop.data.isImpactPositiveFavorable
import com.noop.data.mapJournalAnswersById
import com.noop.data.partitionJournalImpactTiers
import com.noop.data.resolveConfirmedCheckInPayload
import com.noop.data.toParserDescriptor
import com.noop.domain.JournalKind
import com.noop.prefs.NoopPrefs
import com.noop.ui.DAILY_NOTE_CANONICAL
import com.noop.ui.JOURNAL_DEVICE_ID
import com.noop.ui.JournalCatalogItem
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.device.GooseMoreActions
import com.noop.ui.device.GooseMorePage
import com.noop.ui.device.MoreReads
import com.noop.ui.device.MoreSettings
import com.noop.ui.normJournalKey
import com.noop.ui.today.TodayAnswer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseJournalCheckInLogicTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    private fun ranked(
        canonical: String,
        displayName: String,
        outcome: String,
        delta: Double,
        excludesZero: Boolean,
        fdrSignificant: Boolean,
    ): ReducedBehaviourImpact.Ranked = ReducedBehaviourImpact.Ranked(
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
        isPositiveForOutcome = isImpactPositiveFavorable(outcome, delta),
    )

    private fun building(
        canonical: String,
        displayName: String,
        outcome: String,
        minGroupCount: Int,
    ): ReducedBehaviourImpact.Building = ReducedBehaviourImpact.Building(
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

    /** R5-07 (H5): the N-of-1 Lab needs no gate; More always opens it, and the old key only rides in backups. */
    @Test
    fun theLabIsUngatedAndTheRetiredKeyOnlyRestores() {
        val ctx = RuntimeEnvironment.getApplication()
        val prefs = NoopPrefs.of(ctx)
        prefs.edit().clear().commit()
        try {
            // Arm 1: freshly reset scratch preferences have no KEY_STRUCTURED_EXPERIMENTS value, yet Lab ("Trials") is reachable from More.
            assertFalse(prefs.contains(NoopPrefs.KEY_STRUCTURED_EXPERIMENTS))
            var labOpenedCount = 0
            val actions = GooseMoreActions(
                onOpenDataSources = {},
                onOpenStrapHub = {},
                onOpenSleepPlanner = {},
                onOpenWristAlerts = {},
                onOpenLocalBackup = {},
                onOpenProfile = {},
                onOpenHealthMonitor = {},
                onOpenBloodworkVault = {},
                onOpenLab = { labOpenedCount++ },
                onOpenHealthspan = {},
                onOpenSettings = {},
                onOpenAbout = {},
            )
            compose.setContent {
                GooseTheme {
                    GooseMorePage(
                        strap = GooseStrapState.NonePaired,
                        synced = null,
                        reads = MoreReads(trials = TodayAnswer.Known(MoreReads.Trials(running = 1, startingLater = 0))),
                        settings = MoreSettings(),
                        version = "0.3.0",
                        today = LocalDate.of(2026, 11, 28),
                        isSample = false,
                        actions = actions,
                        openStrap = {},
                    )
                }
            }
            compose.waitForIdle()
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag("more.trials"))
            compose.onNodeWithTag("more.trials").assertIsDisplayed().performClick()
            compose.waitForIdle()
            assertEquals("Trials row on More must open Lab without any preference gate", 1, labOpenedCount)
            assertEquals(
                "No shipping 'Structured experiments' toggle may appear on More",
                0,
                compose.onAllNodesWithText("Structured experiments").fetchSemanticsNodes().size,
            )

            // Arm 2: legacy backup sidecar containing retired KEY_STRUCTURED_EXPERIMENTS=false restores cleanly without gating Lab.
            val legacySidecarJson = requireNotNull(
                GooseBackupPrefsCodec.encode(mapOf(NoopPrefs.KEY_STRUCTURED_EXPERIMENTS to false)),
            )
            BackupSettingsBridge.applyGoosePrefs(ctx, legacySidecarJson)
            assertTrue(prefs.contains(NoopPrefs.KEY_STRUCTURED_EXPERIMENTS))
            assertFalse(prefs.getBoolean(NoopPrefs.KEY_STRUCTURED_EXPERIMENTS, true))
            val roundTripped = requireNotNull(BackupSettingsBridge.goosePrefsSnapshotJson(ctx))
            assertEquals(false, GooseBackupPrefsCodec.decode(roundTripped)[NoopPrefs.KEY_STRUCTURED_EXPERIMENTS])

            compose.onNodeWithTag("more.trials").performClick()
            compose.waitForIdle()
            assertEquals("Restoring retired KEY_STRUCTURED_EXPERIMENTS=false must never block Lab access", 2, labOpenedCount)

            // Negative control: active diagnostic preference toggles independently of the retired key and reflects observable state changes.
            assertFalse(NoopPrefs.conciergeComposerEnabled(ctx))
            NoopPrefs.setConciergeComposerEnabled(ctx, true)
            assertTrue(NoopPrefs.conciergeComposerEnabled(ctx))
            assertFalse("Active diagnostic toggle must not mutate retired key", prefs.getBoolean(NoopPrefs.KEY_STRUCTURED_EXPERIMENTS, true))
            NoopPrefs.setConciergeComposerEnabled(ctx, false)
            assertFalse(NoopPrefs.conciergeComposerEnabled(ctx))
        } finally {
            prefs.edit().clear().commit()
        }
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
    fun coreJournalDistinctQuestionsReadsDistinctQuestionsWithBoundedFallbackWindow() = kotlinx.coroutines.runBlocking {
        assertEquals(90L, com.noop.core.CoreJournal.CATALOG_FALLBACK_WINDOW_DAYS)

        // Empty sources short-circuit without hitting SQLite.
        assertEquals(emptyList<String>(), com.noop.core.CoreJournal.distinctQuestions(listOf(" ", ""), coreAvailable = true))

        // Unavailable core returns null cleanly so callers fall back to the bounded 90-day window.
        assertNull(com.noop.core.CoreJournal.distinctQuestions(listOf("my-whoop"), coreAvailable = false))

        val calls = mutableListOf<List<String>>()
        val questions = com.noop.core.CoreJournal.distinctQuestions(
            deviceIds = listOf("whoop-1", "my-whoop", "whoop-1", " "),
            reads = com.noop.core.JournalReads { request ->
                calls += request.devices.map { it.value }
                val answers = listOf("Did you take magnesium?", " ", "Did you take magnesium?", "Any alcohol?")
                com.noop.core.Result.Ok(com.noop.core.DistinctQuestionsReply(answers.map { com.noop.core.JournalQuestion(it) }))
            },
            coreAvailable = true,
        )
        assertEquals(listOf(listOf("whoop-1", "my-whoop")), calls)
        assertEquals(listOf("Any alcohol?", "Did you take magnesium?"), questions)
        assertNull(com.noop.core.CoreJournal.distinctQuestions(
            listOf("whoop-1"), com.noop.core.JournalReads { com.noop.core.Result.Err(com.noop.core.CoreStoreError.Stale) }, true,
        ))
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

}
