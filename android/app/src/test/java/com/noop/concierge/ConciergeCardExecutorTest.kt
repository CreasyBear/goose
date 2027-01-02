package com.noop.concierge

import android.app.Application
import android.content.Context
import com.noop.alarm.SmartAlarmStore
import com.noop.biohack.CaffeineDoseProposal
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalProposalOrigin
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingProposal
import com.noop.biohack.ParsedCheckInDraft
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.prefs.NoopPrefs
import com.noop.readmodel.CheckInStored
import com.noop.readmodel.CoreFoodItemView
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodPortionPresetResolver
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class ConciergeCardExecutorTest {

    private class RecordingCommitSink : ConciergeCommitSink {
        val cartWrites = mutableListOf<Pair<List<ConciergeCartWriteLine>, String?>>()
        val quickWrites = mutableListOf<Triple<String, String, String?>>() // (name, origin, photoId)
        val checkInWrites = mutableListOf<Pair<List<JournalProposal>, String>>()
        val moodWrites = mutableListOf<Pair<String, Double>>()
        val alarmWrites = mutableListOf<ConciergeCommand.SetPhoneAlarm>()
        val restModeWrites = mutableListOf<ConciergeCommand.SetRestMode>()
        val travelModeWrites = mutableListOf<ConciergeCommand.SetTravelMode>()
        val removedPhotoIds = mutableListOf<String>()
        var dataChangedCount = 0

        val totalWrites: Int
            get() = cartWrites.size + quickWrites.size + checkInWrites.size + moodWrites.size +
                alarmWrites.size + restModeWrites.size + travelModeWrites.size

        override suspend fun logFoodCart(
            lines: List<ConciergeCartWriteLine>,
            atEpochSec: Long,
            mealSlot: String?,
            fallbackOrigin: String,
            photoId: String?,
        ): Int {
            cartWrites += lines to photoId
            return lines.size
        }

        override suspend fun logFoodQuick(
            name: String,
            kcal: Double,
            proteinG: Double?,
            carbsG: Double?,
            fatG: Double?,
            atEpochSec: Long,
            mealSlot: String?,
            origin: String,
            photoId: String?,
        ): Int {
            quickWrites += Triple(name, origin, photoId)
            return 1
        }

        override suspend fun saveCheckIn(
            dayKey: String,
            proposals: List<JournalProposal>,
            caffeineDoses: List<CaffeineDoseProposal>,
            mealTiming: MealTimingProposal?,
            dailyNoteText: String?,
            saveDailyNote: Boolean,
            provenanceTag: String,
            formId: String,
        ): CheckInStored {
            checkInWrites += proposals to provenanceTag
            return CheckInStored(
                proposals.size + caffeineDoses.size + (if (mealTiming != null) 1 else 0) + (if (saveDailyNote) 1 else 0),
            )
        }

        override suspend fun setMood(dayKey: String, score: Double) {
            moodWrites += dayKey to score
        }

        override suspend fun applyPhoneAlarm(command: ConciergeCommand.SetPhoneAlarm): ConciergePhoneAlarmWriteResult {
            alarmWrites += command
            return ConciergePhoneAlarmWriteResult(applied = true, summary = "Phone Smart Alarm set")
        }

        override suspend fun applyRestMode(command: ConciergeCommand.SetRestMode): Boolean {
            restModeWrites += command
            return true
        }

        override suspend fun applyTravelMode(command: ConciergeCommand.SetTravelMode): Boolean {
            travelModeWrites += command
            return true
        }

        override suspend fun removeQueuedPhoto(jobId: String) {
            removedPhotoIds += jobId
        }

        override fun noteDataChanged() {
            dataChangedCount++
        }
    }

    @Before
    fun setUp() {
        val c = ctx()
        NoopPrefs.of(c).edit().clear().commit()
        c.createDeviceProtectedStorageContext().getSharedPreferences("noop_smart_alarm", Context.MODE_PRIVATE).edit().clear().commit()
        c.getSharedPreferences("noop_smart_alarm", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    private fun stubRepo(): WhoopRepository {
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, _ ->
            throw UnsupportedOperationException("Test DAO stub should not be invoked (${method.name})")
        } as WhoopDao
        return WhoopRepository(dao)
    }

    private fun sampleMealCard(confirmed: Boolean): ConciergeActionCard.MealCard =
        ConciergeActionCard.MealCard(
            cardId = "meal_1",
            dayKey = "2026-11-30",
            createdAtEpochMs = 1_764_500_000_000L,
            rawInput = "photo:job_plate_1",
            provenance = ConciergeProvenance.PHOTO_ESTIMATED,
            confidence = ConciergeConfidence.MEDIUM,
            state = CardResolutionState.READY,
            confirmed = confirmed,
            loggedAtEpochSec = 1_764_500_000L,
            mealSlot = "dinner",
            items = listOf(
                MealCardItem(
                    foodId = "bls_101",
                    name = "Grilled Salmon",
                    grams = 180.0,
                    kcal = 360.0,
                    proteinG = 38.0,
                    carbsG = 0.0,
                    fatG = 22.0,
                    origin = "barcode",
                    estimated = false,
                    catalogJson = """{"id":"bls_101","name":"Grilled Salmon","source":"bls","per100g":{"energy_kcal":200}}""",
                ),
                MealCardItem(
                    foodId = null,
                    name = "Pad See Ew",
                    grams = 320.0,
                    kcal = 590.0,
                    proteinG = 26.0,
                    carbsG = 68.0,
                    fatG = 22.0,
                    origin = "photo",
                    estimated = true,
                    catalogJson = null,
                ),
            ),
            localPhotoId = "job_plate_1",
            totalKcal = 950.0,
            proteinG = 64.0,
            carbsG = 68.0,
            fatG = 44.0,
        )

    private fun sampleCheckInCard(confirmed: Boolean): ConciergeActionCard.CheckInCard =
        ConciergeActionCard.CheckInCard(
            cardId = "checkin_1",
            dayKey = "2026-11-30",
            createdAtEpochMs = 1_764_500_000_000L,
            rawInput = "No alcohol today, 400mg magnesium, mood 4 out of 5",
            provenance = ConciergeProvenance.VOICE_PARSED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = confirmed,
            draft = ParsedCheckInDraft(
                rawSentence = "No alcohol today, 400mg magnesium, mood 4 out of 5",
                journalProposals = listOf(
                    JournalProposal(
                        canonical = JournalSentenceParser.CANONICAL_ALCOHOL,
                        displayName = "Alcohol",
                        answeredYes = false,
                        numericValue = null,
                        noteSnippet = "no alcohol today",
                        sourceClause = "no alcohol today",
                        origin = JournalProposalOrigin.LOCAL,
                    ),
                    JournalProposal(
                        canonical = JournalSentenceParser.CANONICAL_MAGNESIUM,
                        displayName = "Magnesium",
                        answeredYes = true,
                        numericValue = 400.0,
                        noteSnippet = "400mg magnesium",
                        sourceClause = "400mg magnesium",
                        origin = JournalProposalOrigin.LOCAL,
                    ),
                ),
                caffeineDoses = emptyList(),
                mealTiming = null,
                unmatchedClauses = emptyList(),
            ),
            moodScore = 4.0,
            saveDailyNote = true,
            groundedSynthesisLines = listOf("HRV 58 ms (+6% vs 7d), RHR 52 bpm."),
        )

    private fun sampleAlarmCard(confirmed: Boolean): ConciergeActionCard.CommandCard =
        ConciergeActionCard.CommandCard(
            cardId = "cmd_alarm_1",
            dayKey = "2026-11-30",
            createdAtEpochMs = 1_764_500_000_000L,
            rawInput = "set alarm 6:30 weekdays with 20 minute window",
            provenance = ConciergeProvenance.VOICE_PARSED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = confirmed,
            command = ConciergeCommand.SetPhoneAlarm(
                enabled = true,
                targetMinutes = 6 * 60 + 30,
                windowMinutes = 20,
                weekdays = setOf(2, 3, 4, 5, 6),
            ),
            summaryTitle = "Phone Smart Alarm · 06:30",
            impactSubtitle = "Arms guaranteed phone wake by 06:50 on weekdays (no strap BLE write).",
        )

    private fun sampleBiometricCard(confirmed: Boolean): ConciergeActionCard.BiometricAnswerCard =
        ConciergeActionCard.BiometricAnswerCard(
            cardId = "bio_1",
            dayKey = "2026-11-30",
            createdAtEpochMs = 1_764_500_000_000L,
            rawInput = "why is my HRV down today?",
            provenance = ConciergeProvenance.MEASURED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = confirmed,
            headline = "HRV is 42 ms (-28% vs 7d baseline)",
            detailLines = listOf("Resting HR rose +7 bpm to 61 bpm."),
            citedMetrics = listOf(CitedMetricChip("HRV", "42 ms", "-28% vs 7d")),
            deepLinks = listOf(
                ConciergeDeepLink("Inspect 30d HRV", ConciergeNavTarget.MetricHistory("hrv")),
            ),
        )

    @Test
    fun writesBeforeConfirmIsStrictlyZeroAcrossAllCardTypes() = runTest {
        val sink = RecordingCommitSink()
        val executor = ConciergeCardExecutor(sink)

        assertTrue(executor.commit(sampleMealCard(confirmed = false)) is ConciergeCommitResult.RejectedUnconfirmed)
        assertTrue(executor.commit(sampleCheckInCard(confirmed = false)) is ConciergeCommitResult.RejectedUnconfirmed)
        assertTrue(executor.commit(sampleAlarmCard(confirmed = false)) is ConciergeCommitResult.RejectedUnconfirmed)
        assertTrue(executor.commit(sampleBiometricCard(confirmed = false)) is ConciergeCommitResult.ReadOnly)
        assertTrue(executor.commit(sampleBiometricCard(confirmed = true)) is ConciergeCommitResult.ReadOnly)

        assertEquals("writesBeforeConfirm must be strictly 0", 0, sink.totalWrites)
        assertEquals(0, sink.removedPhotoIds.size)
        assertEquals(0, sink.dataChangedCount)
    }

    @Test
    fun confirmedMealCardPreservesPerLineProvenanceAndPhotoIdAndSweepsQueue() = runTest {
        val sink = RecordingCommitSink()
        val executor = ConciergeCardExecutor(sink)

        val result = executor.commit(sampleMealCard(confirmed = true))
        assertTrue("Expected Committed, got $result", result is ConciergeCommitResult.Committed)
        val committed = result as ConciergeCommitResult.Committed
        assertEquals(2, committed.writtenCount)

        // Catalog item went through logFoodCart with true per-line origin ("barcode") + photoId
        assertEquals(1, sink.cartWrites.size)
        val (cartLines, cartPhotoId) = sink.cartWrites.single()
        assertEquals("job_plate_1", cartPhotoId)
        assertEquals(1, cartLines.size)
        assertEquals("barcode", cartLines.single().origin)
        assertEquals("job_plate_1", cartLines.single().photoId)

        // Direct dish estimate went through logFoodQuick with origin ("photo") + photoId
        assertEquals(1, sink.quickWrites.size)
        val (quickName, quickOrigin, quickPhotoId) = sink.quickWrites.single()
        assertEquals("Pad See Ew", quickName)
        assertEquals("photo", quickOrigin)
        assertEquals("job_plate_1", quickPhotoId)

        // Queued photo swept and data-changed fired
        assertEquals(listOf("job_plate_1"), sink.removedPhotoIds)
        assertEquals(1, sink.dataChangedCount)
    }

    /** A meal that was saved in part is finished by the next tap, and what was saved is not saved again. */
    @Test
    fun aMealSavedInPartIsNotCountedTwice() = runTest {
        val recorded = RecordingCommitSink()
        var isFailing = true
        val sink = object : ConciergeCommitSink by recorded {
            override suspend fun logFoodQuick(
                name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?,
                atEpochSec: Long, mealSlot: String?, origin: String, photoId: String?,
            ): Int {
                check(!isFailing) { "stopped" }
                return recorded.logFoodQuick(name, kcal, proteinG, carbsG, fatG, atEpochSec, mealSlot, origin, photoId)
            }
        }
        val executor = ConciergeCardExecutor(sink)
        assertTrue(executor.commit(sampleMealCard(confirmed = true)) is ConciergeCommitResult.Failed)
        isFailing = false
        assertTrue(executor.commit(sampleMealCard(confirmed = true)) is ConciergeCommitResult.Committed)
        assertEquals(1, recorded.cartWrites.size)
        assertEquals(1, recorded.quickWrites.size)
    }

    @Test
    fun confirmedCheckInCardCommitsJournalProposalsProvenanceAndMood() = runTest {
        val sink = RecordingCommitSink()
        val executor = ConciergeCardExecutor(sink)

        val result = executor.commit(sampleCheckInCard(confirmed = true))
        assertTrue("Expected Committed, got $result", result is ConciergeCommitResult.Committed)

        assertEquals(1, sink.checkInWrites.size)
        val (proposals, tag) = sink.checkInWrites.single()
        assertEquals(2, proposals.size)
        assertEquals("voice-parsed", tag)

        assertEquals(listOf("2026-11-30" to 4.0), sink.moodWrites)
        assertEquals(1, sink.dataChangedCount)
    }

    @Test
    fun confirmedPhoneAlarmCommandUpdatesSmartAlarmStoreWithoutTouchingStrapWritesGate() = runTest {
        val c = ctx()
        assertFalse("Fresh KEY_STRAP_SETTING_WRITES must start false", NoopPrefs.strapSettingWritesEnabled(c))

        val executor = ConciergeCardExecutor.android(c, stubRepo())
        val result = executor.commit(sampleAlarmCard(confirmed = true))
        assertTrue("Expected Committed, got $result", result is ConciergeCommitResult.Committed)

        val alarmStore = SmartAlarmStore.from(c)
        assertTrue("Phone Smart Alarm must be enabled", alarmStore.enabled)
        assertEquals(390, alarmStore.targetMinutes)
        assertEquals(20, alarmStore.windowMinutes)
        assertEquals(setOf(2, 3, 4, 5, 6), alarmStore.weekdays)

        // Hard BLE safety invariant: NEVER flip KEY_STRAP_SETTING_WRITES
        assertFalse("KEY_STRAP_SETTING_WRITES must remain strictly false", NoopPrefs.strapSettingWritesEnabled(c))
    }

    @Test
    fun confirmedRestModeAndTravelModeCommandsPersistAndClearCleanly() = runTest {
        val c = ctx()
        var nowMs = 1_764_500_000_000L
        val executor = ConciergeCardExecutor.android(c, stubRepo(), clock = { nowMs })

        // Enable Travel Mode with baseline freeze
        val travelOn = ConciergeActionCard.CommandCard(
            cardId = "cmd_travel_on",
            dayKey = "2026-11-30",
            createdAtEpochMs = nowMs,
            rawInput = "turn on travel mode",
            provenance = ConciergeProvenance.VOICE_PARSED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = true,
            command = ConciergeCommand.SetTravelMode(enabled = true, freezeBaseline = true),
            summaryTitle = "Travel Mode ON",
            impactSubtitle = "Freezes baselines during timezone shift.",
        )
        assertTrue(executor.commit(travelOn) is ConciergeCommitResult.Committed)
        assertTrue("Travel Mode must be active", NoopPrefs.isTravelModeActive(c, nowMs))
        assertNotNull("Rest Mode window must be synced", NoopPrefs.of(c).getString(ConciergeCardExecutor.REST_MODE_PREF_KEY, null))
        assertFalse("KEY_STRAP_SETTING_WRITES must stay false", NoopPrefs.strapSettingWritesEnabled(c))

        // Disable Travel Mode
        val travelOff = travelOn.copy(
            cardId = "cmd_travel_off",
            command = ConciergeCommand.SetTravelMode(enabled = false, freezeBaseline = true),
        )
        assertTrue(executor.commit(travelOff) is ConciergeCommitResult.Committed)
        assertFalse("Travel Mode must be cleared", NoopPrefs.isTravelModeActive(c, nowMs))
        assertNull("Rest Mode window must be cleared", NoopPrefs.of(c).getString(ConciergeCardExecutor.REST_MODE_PREF_KEY, null))
    }

    @Test
    fun plateVisionPromptParserPreservesDirectMacrosConfidenceFlagsAndGramScaling() {
        val rawJson = """
            {
              "foods": [
                {"name": "Pad See Ew with Chicken", "grams": 320, "kcal": 580, "protein_g": 28, "carbs_g": 64, "fat_g": 22, "confidence": 0.64},
                {"name": "Steamed Broccoli", "grams": 100, "kcal": 35, "protein_g": 2.8, "carbs_g": 7.0, "fat_g": 0.4, "confidence": 0.91}
              ]
            }
        """.trimIndent()

        val card = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = rawJson,
            cardId = "plate_1",
            dayKey = "2026-11-30",
            nowEpochMs = 1_764_500_000_000L,
            localPhotoId = "job_9",
        )

        assertFalse("Parsed plate card must start unconfirmed", card.confirmed)
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, card.provenance)
        assertEquals(2, card.items.size)
        assertTrue("Direct dish macros must not force BLS match", card.items[0].foodId == null && card.items[0].estimated)
        assertEquals("photo", card.items[0].origin)
        assertEquals(ConciergeConfidence.LOW, card.confidence)

        // Shared portion gram stepper (+25g / -25g) scales macros linearly through CoreFoodItemView
        val broccoli = CoreFoodItemView(
            id = "broccoli",
            source = "photo",
            name = card.items[1].name,
            brand = null,
            servingG = 100.0,
            servingLabel = null,
            per100g = mapOf("energy_kcal" to 35.0, "protein_g" to 2.8, "carbs_g" to 7.0, "fat_g" to 0.4),
            barcode = null,
        )
        val (plus25Grams, _) = FoodPortionPresetResolver.stepPortion(100.0, +1, servingG = null, servingLabel = null, preferServingStep = false)
        assertEquals(125.0, plus25Grams, 1e-6)
        assertEquals(43.75, broccoli.scaled(plus25Grams).getValue("energy_kcal"), 0.1)
        val (minus25Grams, _) = FoodPortionPresetResolver.stepPortion(plus25Grams, -1, servingG = null, servingLabel = null, preferServingStep = false)
        assertEquals(100.0, minus25Grams, 1e-6)
        assertEquals(35.0, broccoli.scaled(minus25Grams).getValue("energy_kcal"), 0.1)
    }

    @Test
    fun foodCaptureStagesProvenanceAndExecutorForwardsItOnEveryLine() = runTest {
        assertEquals("barcode", FoodCaptureEntryMode.Barcode.provenanceOrigin())
        assertEquals("label", FoodCaptureEntryMode.LabelOcr.provenanceOrigin())
        assertEquals("quick", FoodCaptureEntryMode.QuickMacro.provenanceOrigin())
        assertEquals("voice", FoodCaptureEntryMode.QuickMacro.provenanceOrigin(voiceQueryActive = true))
        assertEquals("photo", FoodCaptureEntryMode.CoachPhoto.provenanceOrigin(hasPhotoAttachment = true))
        assertEquals("coach", FoodCaptureEntryMode.CoachPhoto.provenanceOrigin(hasPhotoAttachment = false))
        assertEquals("online", FoodCaptureEntryMode.Main.provenanceOrigin(isOnlineHit = true))
        assertEquals("voice", FoodCaptureEntryMode.Main.provenanceOrigin(voiceQueryActive = true))

        val sink = RecordingCommitSink()
        val executor = ConciergeCardExecutor(sink)
        val multiProvenanceCard = ConciergeActionCard.MealCard(
            cardId = "meal_prov",
            dayKey = "2026-11-30",
            createdAtEpochMs = 1_764_500_000_000L,
            rawInput = "mixed origins",
            provenance = ConciergeProvenance.TEXT_PARSED,
            confidence = ConciergeConfidence.HIGH,
            confirmed = true,
            loggedAtEpochSec = 1_764_500_000L,
            mealSlot = "lunch",
            items = listOf(
                MealCardItem(
                    foodId = "bls_1",
                    name = "Skyr",
                    grams = 170.0,
                    kcal = 107.0,
                    proteinG = 19.0,
                    carbsG = 6.0,
                    fatG = 0.3,
                    origin = FoodCaptureEntryMode.LabelOcr.provenanceOrigin(),
                    estimated = false,
                    catalogJson = """{"id":"bls_1","name":"Skyr","source":"bls","per100g":{"energy_kcal":63}}""",
                ),
                MealCardItem(
                    foodId = null,
                    name = "Whey Shake",
                    grams = null,
                    kcal = 160.0,
                    proteinG = 32.0,
                    carbsG = 3.0,
                    fatG = 2.0,
                    origin = FoodCaptureEntryMode.QuickMacro.provenanceOrigin(),
                    estimated = false,
                    catalogJson = null,
                ),
            ),
            totalKcal = 267.0,
            proteinG = 51.0,
            carbsG = 9.0,
            fatG = 2.3,
        )
        assertTrue(executor.commit(multiProvenanceCard) is ConciergeCommitResult.Committed)
        assertEquals("label", sink.cartWrites.single().first.single().origin)
        assertEquals("quick", sink.quickWrites.single().second)
    }

    @Test
    fun h1_multiDomainSystemPromptSchemaParsesEndToEndThroughParseTier1MultiDomainJson() {
        assertTrue(JournalSentenceParser.STARTER_CANONICALS.isNotEmpty())

        // Model reply conforming verbatim to Tier-1 multi-domain JSON schema
        val modelReply = """
            {
              "foods": [
                {"name": "Grilled Chicken Bowl", "grams": 320, "kcal": 520, "protein_g": 46, "carbs_g": 44, "fat_g": 16, "confidence": 0.88}
              ],
              "journal": [
                {"canonical": "Did you drink any alcohol?", "yes": false, "numeric": null, "note": "zero alcohol"},
                {"canonical": "Did you take magnesium?", "yes": true, "numeric": 400, "note": "400mg before bed"}
              ],
              "mood": 4.5,
              "commands": [
                {"type": "set_phone_alarm", "enabled": true, "target_minutes": 420, "window_minutes": 20, "weekdays": [2, 3, 4, 5, 6]}
              ],
              "synthesis": [
                "HRV rose +8% vs 7d baseline after an alcohol-free night."
              ]
            }
        """.trimIndent()

        val date = LocalDate.of(2026, 11, 30)
        val cards = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = modelReply,
            rawInput = "Voice note",
            inputMode = ConciergeInputMode.VOICE,
            date = date,
            zone = ZoneOffset.UTC,
            plannedBedtimeEpochSec = date.atTime(23, 0).toEpochSecond(ZoneOffset.UTC),
            nowEpochMs = 1_764_500_000_000L,
        )

        val meal = cards.filterIsInstance<ConciergeActionCard.MealCard>().singleOrNull()
        val checkIn = cards.filterIsInstance<ConciergeActionCard.CheckInCard>().singleOrNull()
        val command = cards.filterIsInstance<ConciergeActionCard.CommandCard>().singleOrNull()

        assertNotNull("Expected MealCard parsed from multi-domain schema", meal)
        assertNotNull("Expected CheckInCard parsed from multi-domain schema", checkIn)
        assertNotNull("Expected CommandCard parsed from multi-domain schema", command)

        assertEquals(1, meal!!.items.size)
        assertEquals(2, checkIn!!.draft.journalProposals.size)
        assertEquals(JournalSentenceParser.CANONICAL_ALCOHOL, checkIn.draft.journalProposals[0].canonical)
        assertFalse(checkIn.draft.journalProposals[0].answeredYes)
        assertEquals(JournalSentenceParser.CANONICAL_MAGNESIUM, checkIn.draft.journalProposals[1].canonical)
        assertTrue(checkIn.draft.journalProposals[1].answeredYes)
        assertEquals(400.0, checkIn.draft.journalProposals[1].numericValue ?: 0.0, 1e-6)
        assertEquals(4.5, checkIn.moodScore ?: 0.0, 1e-6)
        assertEquals(listOf("HRV rose +8% vs 7d baseline after an alcohol-free night."), checkIn.groundedSynthesisLines)

        val alarm = command!!.command as ConciergeCommand.SetPhoneAlarm
        assertTrue(alarm.enabled)
        assertEquals(420, alarm.targetMinutes)
        assertEquals(20, alarm.windowMinutes)
        assertEquals(setOf(2, 3, 4, 5, 6), alarm.weekdays)

        for (card in cards) {
            assertFalse("Every Tier-1 parsed card must start unconfirmed", card.confirmed)
            val validation = ConciergeCardValidator.validate(card)
            assertTrue("Card ${card.cardId} failed validation: ${validation.errors}", validation.valid)
        }
    }

    @Test
    fun m2_and_l3_coachOffPhotoFallbackShowsActionsAndQuickMacroPreservesNullGramsAndTruthfulBadges() {
        // [M2] Coach OFF (0 0 0 0) photo fallback returns state=READY, items=[], fallbackActions=[...]
        val coachOffCard = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
            cardId = "photo_offline_1",
            dayKey = "2026-11-30",
            nowEpochMs = 1_764_500_000_000L,
            localPhotoId = "job_off_1",
            tier1Enabled = false,
        )
        assertEquals(CardResolutionState.READY, coachOffCard.state)
        assertTrue(coachOffCard.items.isEmpty())
        assertTrue(coachOffCard.fallbackActions.isNotEmpty())
        assertTrue(coachOffCard.fallbackActions.containsAll(listOf("scan_label_ocr", "voice_describe", "quick_kcal")))

        // [L3] Gram-less quick macro preserves grams=null and truthful non-photo badges
        val quickItem = MealCardItem(
            foodId = null,
            name = "Protein shake",
            grams = null,
            kcal = 320.0,
            proteinG = 40.0,
            carbsG = 15.0,
            fatG = 8.0,
            origin = "voice",
            estimated = false,
        )
        assertNull("Gram-less quick macro must not fabricate 100g", quickItem.grams)
        assertEquals("VOICE PARSED", ConciergeProvenance.VOICE_PARSED.badge)
        assertEquals("PHOTO ESTIMATED", ConciergeProvenance.PHOTO_ESTIMATED.badge)
    }
}
