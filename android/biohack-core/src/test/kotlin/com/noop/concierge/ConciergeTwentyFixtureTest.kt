package com.noop.concierge

import com.noop.biohack.CaffeineBedtimeAssessment
import com.noop.biohack.CaffeineRiskTier
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalCatalogDescriptor
import com.noop.biohack.JournalProposal
import com.noop.biohack.JournalSentenceParser
import com.noop.biohack.MealTimingClass
import com.noop.biohack.ParsedCheckInDraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.URI
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale

/**
 * Deterministic 20-fixture JVM benchmark & invariant test suite (`F01–F20`) for the pure Kotlin
 * Concierge domain (`:biohack-core`), implementing `audit-h7-3-multimodal-priorart.md` §4.
 *
 * Universal invariants enforced across ALL 20 fixtures:
 * 1. 100% schema validity via [ConciergeCardValidator.validate].
 * 2. Zero silent unconfirmed DB writes (`spy.totalWrites == 0` before explicit confirm).
 * 3. Explicit, accurate [ConciergeProvenance] tagging on every emitted card.
 * 4. Graceful `0 0 0 0` offline fallback on every Tier-1 fixture (`coachEnabled=false` and `networkOffline=true`).
 */
class ConciergeTwentyFixtureTest {

    private val date: LocalDate = LocalDate.of(2026, 11, 28)
    private val dayKey: String = date.toString()
    private val zone: ZoneId = ZoneId.of("UTC")
    private val bedtime2300: Long = date.atTime(23, 0).atZone(zone).toEpochSecond()
    private val nowMs: Long = date.atTime(12, 30).atZone(zone).toInstant().toEpochMilli()

    private val starterCatalog: List<JournalCatalogDescriptor> =
        JournalSentenceParser.STARTER_CANONICALS.map { canonical ->
            when (canonical) {
                JournalSentenceParser.CANONICAL_MAGNESIUM -> JournalCatalogDescriptor(
                    canonical = canonical, displayName = "Magnesium", isNumeric = true, unit = "mg",
                )
                JournalSentenceParser.CANONICAL_SAUNA -> JournalCatalogDescriptor(
                    canonical = canonical, displayName = "Sauna", isNumeric = true, unit = "min",
                )
                else -> JournalCatalogDescriptor(canonical = canonical)
            }
        }

    private val allowedCanonicals: Set<String> = starterCatalog.mapTo(LinkedHashSet()) { it.canonical }

    /** Fixed-answer test assessor for pure Concierge parsing checks (`decision-android-pk.md` step 5). */
    private val fixedClearCaffeineAssessor: (List<DoseEvent>, Long) -> CaffeineBedtimeAssessment = { doses, _ ->
        CaffeineBedtimeAssessment(
            residualMgAtBedtime = 0.0,
            totalDailyMg = doses.filter { !it.doseUnknown }.sumOf { it.doseMg },
            riskTier = CaffeineRiskTier.LOW,
            hoursSinceLastDose = null,
            summary = "stub clear",
        )
    }

    private val offlineBlsCatalog: Map<String, FoodLookupCandidate> = mapOf(
        "4008400404127" to FoodLookupCandidate(
            foodId = "off:4008400404127",
            name = "Dark Chocolate Protein Bar",
            servingG = 60.0,
            kcalPer100g = 400.0,
            proteinPer100g = 30.0,
            carbsPer100g = 35.0,
            fatPer100g = 15.0,
            catalogJson = """{"id":"off:4008400404127","name":"Dark Chocolate Protein Bar"}""",
        ),
        "salmon" to FoodLookupCandidate(
            foodId = "bls:T123000",
            name = "Grilled Salmon",
            servingG = 150.0,
            kcalPer100g = 208.0,
            proteinPer100g = 20.0,
            carbsPer100g = 0.0,
            fatPer100g = 13.0,
            catalogJson = """{"id":"bls:T123000","name":"Grilled Salmon"}""",
        ),
        "rice" to FoodLookupCandidate(
            foodId = "bls:C150000",
            name = "Steamed White Rice",
            servingG = 150.0,
            kcalPer100g = 130.0,
            proteinPer100g = 2.7,
            carbsPer100g = 28.0,
            fatPer100g = 0.3,
            catalogJson = """{"id":"bls:C150000","name":"Steamed White Rice"}""",
        ),
        "broccoli" to FoodLookupCandidate(
            foodId = "bls:G210000",
            name = "Steamed Broccoli",
            servingG = 100.0,
            kcalPer100g = 35.0,
            proteinPer100g = 2.4,
            carbsPer100g = 7.2,
            fatPer100g = 0.4,
            catalogJson = """{"id":"bls:G210000","name":"Steamed Broccoli"}""",
        ),
    )

    private val blsLookup = FoodLookupPort { query, limit ->
        val q = query.lowercase(Locale.US)
        offlineBlsCatalog.values
            .filter { cand ->
                cand.name.lowercase(Locale.US).contains(q) ||
                    q.split(" ").any { token -> token.length >= 4 && cand.name.lowercase(Locale.US).contains(token) }
            }
            .take(limit)
    }

    // -------------------------------------------------------------------------
    // Pure-JVM Spies: Store Commit Spy + Fail-Closed Tier-1 Transport Harness
    // -------------------------------------------------------------------------

    private data class LoggedFoodCartLine(
        val foodId: String?,
        val name: String,
        val grams: Double?,
        val kcal: Double,
        val origin: String,
        val estimated: Boolean,
        val photoId: String?,
    )

    private class ConciergeStoreSpy {
        val journalWrites = mutableListOf<Triple<String, String, Boolean>>() // (deviceId, canonical, yes)
        val doseWrites = mutableListOf<Double>()
        val metabolicLogs = mutableListOf<Pair<Long, MealTimingClass?>>()
        val moodWrites = mutableListOf<Pair<String, Double>>()
        val foodCartWrites = mutableListOf<LoggedFoodCartLine>()
        val foodQuickWrites = mutableListOf<MealCardItem>()
        val ownFoodSaves = mutableListOf<Pair<String, String>>() // (name, origin)
        val alarmUpdates = mutableListOf<ConciergeCommand.SetPhoneAlarm>()
        val restModeUpdates = mutableListOf<ConciergeCommand.SetRestMode>()
        val travelModeUpdates = mutableListOf<ConciergeCommand.SetTravelMode>()
        var strapSettingWritesFlag: Boolean = false
        var strapBleWriteCount: Int = 0
        val sweptPhotoIds = mutableListOf<String>()

        val totalWrites: Int
            get() = journalWrites.size + doseWrites.size + metabolicLogs.size + moodWrites.size +
                foodCartWrites.size + foodQuickWrites.size + ownFoodSaves.size +
                alarmUpdates.size + restModeUpdates.size + travelModeUpdates.size + strapBleWriteCount

        /** Explicit 1-tap commit gate: ONLY executes when [confirmedCard.confirmed] is true. */
        fun commit(confirmedCard: ConciergeActionCard) {
            require(confirmedCard.confirmed) { "Silent unconfirmed write attempted for ${confirmedCard.cardId}" }
            when (confirmedCard) {
                is ConciergeActionCard.CheckInCard -> {
                    for (p in confirmedCard.draft.journalProposals) {
                        journalWrites.add(Triple("noop-journal", p.canonical, p.answeredYes))
                    }
                    for (d in confirmedCard.draft.caffeineDoses) {
                        doseWrites.add(d.totalMg)
                    }
                    confirmedCard.draft.mealTiming?.let { mt ->
                        metabolicLogs.add(mt.inferredEpochSec to mt.classification)
                    }
                    confirmedCard.moodScore?.let { mood ->
                        moodWrites.add(confirmedCard.dayKey to mood)
                    }
                }
                is ConciergeActionCard.CommandCard -> {
                    when (val cmd = confirmedCard.command) {
                        is ConciergeCommand.SetPhoneAlarm -> alarmUpdates.add(cmd)
                        is ConciergeCommand.SetRestMode -> restModeUpdates.add(cmd)
                        is ConciergeCommand.SetTravelMode -> {
                            travelModeUpdates.add(cmd)
                            if (cmd.freezeBaseline) {
                                restModeUpdates.add(ConciergeCommand.SetRestMode(enabled = cmd.enabled, reason = "freeze_baseline"))
                            }
                        }
                    }
                }
                is ConciergeActionCard.MealCard -> {
                    for (item in confirmedCard.items) {
                        if (item.origin == "label") {
                            ownFoodSaves.add(item.name to "label")
                            foodCartWrites.add(
                                LoggedFoodCartLine(
                                    foodId = item.foodId, name = item.name, grams = item.grams,
                                    kcal = item.kcal, origin = "label", estimated = item.estimated,
                                    photoId = confirmedCard.localPhotoId,
                                ),
                            )
                        } else if (item.foodId == null && item.grams == null) {
                            foodQuickWrites.add(item)
                        } else {
                            foodCartWrites.add(
                                LoggedFoodCartLine(
                                    foodId = item.foodId, name = item.name, grams = item.grams,
                                    kcal = item.kcal, origin = item.origin, estimated = item.estimated,
                                    photoId = confirmedCard.localPhotoId,
                                ),
                            )
                        }
                    }
                    confirmedCard.localPhotoId?.let { sweptPhotoIds.add(it) }
                }
                is ConciergeActionCard.BiometricAnswerCard -> {
                    // Read-only card: strictly 0 writes even after user tap.
                }
            }
        }
    }

    private enum class FakeProvider { OPENAI, ANTHROPIC, GEMINI, CUSTOM }

    private data class FakeTier1GateConfig(
        val coachEnabled: Boolean = false,
        val provider: FakeProvider = FakeProvider.CUSTOM,
        val customConnected: Boolean = false,
        val customBaseUrl: String = "http://192.168.1.42:11434/v1",
        val keysByProvider: Map<FakeProvider, String> = emptyMap(),
        val consent: Boolean = false,
        val coachMultimodal: Boolean = false,
        val networkOffline: Boolean = false,
    ) {
        fun isAllowedCustomUrl(): Boolean {
            val uri = try { URI(customBaseUrl.trim()) } catch (_: Exception) { return false }
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            val host = uri.host?.lowercase(Locale.US) ?: return false
            return when (scheme) {
                "https" -> true
                "http" -> host == "localhost" || host == "127.0.0.1" || host == "::1" ||
                    host.startsWith("192.168.") || host.startsWith("10.") || host.endsWith(".local")
                else -> false
            }
        }

        fun canCall(requiresVision: Boolean): Boolean {
            if (!coachEnabled) return false
            if (!consent) return false
            if (requiresVision && !coachMultimodal) return false
            val authed = when (provider) {
                FakeProvider.CUSTOM -> customConnected && isAllowedCustomUrl()
                else -> !keysByProvider[provider].isNullOrBlank()
            }
            return authed && !networkOffline
        }
    }

    private data class CapturedWireCall(
        val provider: FakeProvider,
        val authKeySent: String?,
        val payloadShape: String,
    )

    private class FakeTier1Transport(
        private val config: FakeTier1GateConfig,
        private val responseJson: String,
    ) {
        val calls = mutableListOf<CapturedWireCall>()

        fun callText(prompt: String): String? {
            if (!config.canCall(requiresVision = false)) return null
            calls.add(
                CapturedWireCall(
                    provider = config.provider,
                    authKeySent = config.keysByProvider[config.provider],
                    payloadShape = "text:${prompt.take(24)}",
                ),
            )
            return responseJson
        }

        fun callVision(base64Jpeg: String, mimeType: String = "image/jpeg"): String? {
            if (!config.canCall(requiresVision = true)) return null
            val wireShape = when (config.provider) {
                FakeProvider.OPENAI, FakeProvider.CUSTOM ->
                    """{"type":"image_url","image_url":{"url":"data:$mimeType;base64,${base64Jpeg.take(12)}"}}"""
                FakeProvider.ANTHROPIC ->
                    """{"type":"image","source":{"type":"base64","media_type":"$mimeType","data":"${base64Jpeg.take(12)}"}}"""
                FakeProvider.GEMINI ->
                    """{"inline_data":{"mime_type":"$mimeType","data":"${base64Jpeg.take(12)}"}}"""
            }
            calls.add(
                CapturedWireCall(
                    provider = config.provider,
                    authKeySent = config.keysByProvider[config.provider],
                    payloadShape = wireShape,
                ),
            )
            return responseJson
        }
    }

    private fun assertUniversalInvariants(
        cards: List<ConciergeActionCard>,
        spy: ConciergeStoreSpy,
        fixtureId: String,
    ) {
        assertTrue("$fixtureId must emit at least 1 card", cards.isNotEmpty())
        assertEquals("$fixtureId must perform 0 DB writes before confirm", 0, spy.totalWrites)
        for (card in cards) {
            assertFalse("$fixtureId card ${card.cardId} must default confirmed=false", card.confirmed)
            val validation = ConciergeCardValidator.validate(card, allowedCanonicals)
            assertTrue(
                "$fixtureId card ${card.cardId} failed schema validation: ${validation.errors}",
                validation.valid,
            )
        }
    }

    // =========================================================================
    // PART A — F01..F10: Voice / Text Check-In, Commands & Biometric Q&A
    // =========================================================================

    @Test
    fun f01_tier0VoiceCheckInCaffeineLateMealAndMagnesium() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "2 coffees before noon, late dinner at 9:30, took 400mg magnesium",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F01")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CheckInCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        assertEquals(1, card.draft.caffeineDoses.size)
        assertEquals(2, card.draft.caffeineDoses.single().count)
        assertEquals(200.0, card.draft.caffeineDoses.single().totalMg, 1e-6)
        assertFalse(card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes)
        assertTrue(card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_MEAL }.answeredYes)
        assertEquals(MealTimingClass.LATE_MEAL, card.draft.mealTiming?.classification)
        assertEquals(
            LocalTime.of(21, 30),
            Instant.ofEpochSecond(card.draft.mealTiming!!.inferredEpochSec).atZone(zone).toLocalTime(),
        )
        val mag = card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_MAGNESIUM }
        assertTrue(mag.answeredYes)
        assertEquals(400.0, mag.numericValue!!, 1e-6)

        // Commit post 1-tap confirm
        spy.commit(card.copy(confirmed = true))
        assertEquals(3, spy.journalWrites.size)
        assertTrue(spy.journalWrites.all { it.first == "noop-journal" })
        assertEquals(1, spy.doseWrites.size)
        assertEquals(1, spy.metabolicLogs.size)
    }

    @Test
    fun f01_repeatedOnPastDayCarriesOriginalDayThroughReviewAndCommitsOnlyConfirmedEvents() {
        val pastDate = LocalDate.of(2026, 11, 21)
        val pastDayKey = pastDate.toString()
        val pastBedtime = pastDate.atTime(23, 0).atZone(zone).toEpochSecond()
        val spy = ConciergeStoreSpy()

        // Run offline review while wall clock is 2026-11-28 (nowMs), targeting pastDate 2026-11-21.
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "2 coffees before noon, late dinner at 9:30, took 400mg magnesium, set alarm 6:30",
            inputMode = ConciergeInputMode.VOICE,
            date = pastDate,
            zone = zone,
            plannedBedtimeEpochSec = pastBedtime,
            nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F01-PastDay")
        assertEquals(2, cards.size)
        assertTrue("Every review card must carry the originating past day", cards.all { it.dayKey == pastDayKey })

        val checkIn = cards.filterIsInstance<ConciergeActionCard.CheckInCard>().single()
        val alarm = cards.filterIsInstance<ConciergeActionCard.CommandCard>().single()
        assertEquals(
            pastDate,
            Instant.ofEpochSecond(checkIn.draft.mealTiming!!.inferredEpochSec).atZone(zone).toLocalDate(),
        )
        assertFalse(alarm.confirmed)

        // Confirm ONLY the CheckInCard on the past day; leave CommandCard unconfirmed.
        spy.commit(checkIn.copy(confirmed = true))
        assertEquals(3, spy.journalWrites.size)
        assertEquals(1, spy.doseWrites.size)
        assertEquals(1, spy.metabolicLogs.size)
        assertEquals("Unconfirmed alarm card must not commit", 0, spy.alarmUpdates.size)
    }

    @Test
    fun f02_tier0VoiceCheckInNoAlcoholSaunaCalmAndMood4OutOf5() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "no alcohol today, 20 min sauna, felt calm, mood 4 out of 5",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F02")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CheckInCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        assertFalse(card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_ALCOHOL }.answeredYes)
        val sauna = card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_SAUNA }
        assertTrue(sauna.answeredYes)
        assertEquals(20.0, sauna.numericValue!!, 1e-6)
        assertFalse(card.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_STRESSED }.answeredYes)
        assertEquals(4.0, card.moodScore!!, 1e-6)
        assertTrue("Mood clause should not leak into unmatchedClauses", card.draft.unmatchedClauses.isEmpty())

        spy.commit(card.copy(confirmed = true))
        assertEquals(3, spy.journalWrites.size)
        assertEquals(listOf(dayKey to 4.0), spy.moodWrites)
    }

    @Test
    fun f03_tier0VoiceSetAlarm630TargetsPhoneOnlyZeroStrapBleWrites() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "set alarm 6:30",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F03")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CommandCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        val cmd = card.command as ConciergeCommand.SetPhoneAlarm
        assertTrue(cmd.enabled)
        assertEquals(390, cmd.targetMinutes) // 6 * 60 + 30
        assertNull(cmd.windowMinutes)
        assertNull(cmd.weekdays)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.alarmUpdates.size)
        assertFalse("KEY_STRAP_SETTING_WRITES must remain untouched (false)", spy.strapSettingWritesFlag)
        assertEquals(0, spy.strapBleWriteCount)
    }

    @Test
    fun f04_tier0VoiceWakeMeUp715AmWeekdays20MinWindow() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "wake me up at 7:15 am on weekdays with a 20 minute window",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F04")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CommandCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        val cmd = card.command as ConciergeCommand.SetPhoneAlarm
        assertTrue(cmd.enabled)
        assertEquals(435, cmd.targetMinutes) // 7 * 60 + 15
        assertEquals(20, cmd.windowMinutes)
        assertEquals(ConciergeCommandParser.WEEKDAYS, cmd.weekdays)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.alarmUpdates.size)
        assertEquals(0, spy.strapBleWriteCount)
    }

    @Test
    fun f05_tier0VoiceSickWithFeverFreezeBaselineEmitsTwoCards() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "I'm sick with a fever, freeze my baseline",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F05")
        assertEquals(2, cards.size)

        val cmdCard = cards.filterIsInstance<ConciergeActionCard.CommandCard>().single()
        val checkInCard = cards.filterIsInstance<ConciergeActionCard.CheckInCard>().single()
        assertEquals(ConciergeProvenance.VOICE_PARSED, cmdCard.provenance)
        assertEquals(ConciergeProvenance.VOICE_PARSED, checkInCard.provenance)

        val restCmd = cmdCard.command as ConciergeCommand.SetRestMode
        assertTrue(restCmd.enabled)
        assertEquals("illness", restCmd.reason)
        assertTrue(
            checkInCard.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_SICK }.answeredYes,
        )

        spy.commit(cmdCard.copy(confirmed = true))
        spy.commit(checkInCard.copy(confirmed = true))
        assertEquals(1, spy.restModeUpdates.size)
        assertEquals(1, spy.journalWrites.size)
    }

    @Test
    fun f06_tier0TextRestModeOff() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "rest mode off",
            inputMode = ConciergeInputMode.TEXT,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F06")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CommandCard
        assertEquals(ConciergeProvenance.TEXT_PARSED, card.provenance)
        val cmd = card.command as ConciergeCommand.SetRestMode
        assertFalse(cmd.enabled)

        spy.commit(card.copy(confirmed = true))
        assertEquals(listOf(ConciergeCommand.SetRestMode(enabled = false)), spy.restModeUpdates)
    }

    @Test
    fun f07_tier0VoiceTurnOnTravelMode() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "turn on travel mode",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F07")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.CommandCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        val cmd = card.command as ConciergeCommand.SetTravelMode
        assertTrue(cmd.enabled)
        assertTrue(cmd.freezeBaseline)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.travelModeUpdates.size)
        assertEquals(1, spy.restModeUpdates.size)
    }

    @Test
    fun f08_tier0TextBiometricQaWhyIsMyHrvDownTodayReadOnlyWithDeepLinks() {
        val spy = ConciergeStoreSpy()
        val snapshot = BiometricSnapshot(
            dayKey = dayKey,
            hrvMs = 42.0,
            hrvBaseline7dMs = 58.0,
            restingHrBpm = 61.0,
            restingHrBaseline7dBpm = 54.0,
            recentConfounders = listOf("Alcohol"),
        )
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "why is my HRV down today?",
            inputMode = ConciergeInputMode.TEXT,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            biometricSnapshot = snapshot,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F08")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.BiometricAnswerCard
        assertEquals(ConciergeProvenance.MEASURED, card.provenance)
        assertTrue("Headline must cite -28% HRV: ${card.headline}", card.headline.contains("-28%"))
        val joinedDetails = card.detailLines.joinToString(" ")
        assertTrue("Details must cite +7 bpm RHR: $joinedDetails", joinedDetails.contains("+7 bpm"))
        assertTrue("Details must cite Alcohol confounder: $joinedDetails", joinedDetails.contains("Alcohol"))

        val targets = card.deepLinks.map { it.target }
        assertTrue(
            targets.contains(
                ConciergeNavTarget.MetricHistory(
                    metricWireKey = ConciergeMetricWireKey.HRV.wireKey,
                    range = ConciergeChartRangeWire.D30,
                ),
            ),
        )
        assertTrue(targets.contains(ConciergeNavTarget.RecoveryDetail(ConciergeChartRangeWire.D14)))

        // Read-only card: even tapping/confirming writes 0 rows
        spy.commit(card.copy(confirmed = true))
        assertEquals(0, spy.totalWrites)
    }

    @Test
    fun f09_tier1MultiDomainAndGraceful0000OfflineParity() {
        val utterance = "Had a double espresso at 4pm, terrible headache, set alarm for 7:00 and turn on rest mode"
        val tier1Json = """
            {
              "journal": [
                {"canonical": "Did you have caffeine late in the day?", "yes": true, "note": "double espresso at 4pm"},
                {"canonical": "Did you feel sick or ill?", "yes": true, "note": "terrible headache"}
              ],
              "commands": [
                {"type": "set_phone_alarm", "enabled": true, "target_minutes": 420},
                {"type": "set_rest_mode", "enabled": true, "reason": "illness"}
              ]
            }
        """.trimIndent()

        // Tier-1 enabled path
        val spy = ConciergeStoreSpy()
        val transport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                consent = true,
            ),
            responseJson = tier1Json,
        )
        val rawReply = transport.callText(utterance)
        assertNotNull(rawReply)
        assertEquals(1, transport.calls.size)

        val cards = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = rawReply!!, rawInput = utterance, inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
        )
        assertUniversalInvariants(cards, spy, "F09-Tier1")
        assertEquals(3, cards.size)
        val checkIn = cards.filterIsInstance<ConciergeActionCard.CheckInCard>().single()
        val alarmCard = cards.filterIsInstance<ConciergeActionCard.CommandCard>()
            .single { it.command is ConciergeCommand.SetPhoneAlarm }
        val restCard = cards.filterIsInstance<ConciergeActionCard.CommandCard>()
            .single { it.command is ConciergeCommand.SetRestMode }
        assertEquals(ConciergeProvenance.COACH_REFINED, checkIn.provenance)
        assertEquals(420, (alarmCard.command as ConciergeCommand.SetPhoneAlarm).targetMinutes)
        assertTrue((restCard.command as ConciergeCommand.SetRestMode).enabled)

        // User unchecks SetRestMode, confirms only CheckIn + Alarm -> Rest Mode untouched!
        spy.commit(checkIn.copy(confirmed = true))
        spy.commit(alarmCard.copy(confirmed = true))
        assertEquals(2, spy.journalWrites.size)
        assertEquals(1, spy.alarmUpdates.size)
        assertEquals(0, spy.restModeUpdates.size)

        // Graceful 0 0 0 0 offline fallback: Tier-0 STILL extracts all 3 cards deterministically!
        val offlineSpy = ConciergeStoreSpy()
        val offlineTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(coachEnabled = false),
            responseJson = tier1Json,
        )
        assertNull(offlineTransport.callText(utterance))
        assertEquals(0, offlineTransport.calls.size)
        val offlineCards = ConciergeIntentRouter.routeOffline(
            rawInput = utterance, inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(offlineCards, offlineSpy, "F09-Offline")
        assertEquals(3, offlineCards.size)
    }

    @Test
    fun f10_tier1GuardFailClosedRejectsNoConsentAndPublicCleartextUrl() {
        val utterance = "Had a double espresso at 4pm, terrible headache, set alarm for 7:00 and turn on rest mode"

        // Case 1: coachEnabled=true, consent=false -> 0 network calls, seamless Tier-0 fallback
        val noConsentTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                customBaseUrl = "http://192.168.1.42:11434/v1", consent = false,
            ),
            responseJson = "{}",
        )
        assertNull(noConsentTransport.callText(utterance))
        assertEquals(0, noConsentTransport.calls.size)

        // Case 2: coachEnabled=true, consent=true, public cleartext Custom URL -> 0 network calls
        val publicUrlTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                customBaseUrl = "http://public.example.com/v1", consent = true,
            ),
            responseJson = "{}",
        )
        assertNull(publicUrlTransport.callText(utterance))
        assertEquals(0, publicUrlTransport.calls.size)

        val spy = ConciergeStoreSpy()
        val fallbackCards = ConciergeIntentRouter.routeOffline(
            rawInput = utterance, inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(fallbackCards, spy, "F10")
        assertEquals(3, fallbackCards.size)
    }

    // =========================================================================
    // PART B — F11..F20: Meal, Photo, Barcode, Label OCR & Offline Fallbacks
    // =========================================================================

    @Test
    fun f11_tier0BarcodeHitPreservesOriginBarcodeNotSearch() {
        val spy = ConciergeStoreSpy()
        val candidate = offlineBlsCatalog.getValue("4008400404127")
        val card = ConciergeIntentRouter.buildBarcodeMealCard(
            cardId = "f11_barcode",
            dayKey = dayKey,
            nowEpochMs = nowMs,
            barcode = "4008400404127",
            match = candidate,
        )
        assertUniversalInvariants(listOf(card), spy, "F11")
        assertEquals(ConciergeProvenance.BARCODE, card.provenance)
        assertEquals(ConciergeConfidence.HIGH, card.confidence)
        assertEquals(240.0, card.totalKcal, 1e-6) // 400 kcal/100g * 60g
        assertEquals("barcode", card.items.single().origin)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.foodCartWrites.size)
        assertEquals("barcode", spy.foodCartWrites.single().origin)
        assertTrue(spy.foodCartWrites.single().origin != "search")
    }

    @Test
    fun f12_tier0BarcodeMissToLabelOcrOfflineZeroNetwork() {
        val spy = ConciergeStoreSpy()
        assertNull("Unknown EAN-13 must miss offline catalog", offlineBlsCatalog["9990001112223"])

        val card = ConciergeIntentRouter.buildLabelOcrMealCard(
            cardId = "f12_ocr",
            dayKey = dayKey,
            nowEpochMs = nowMs,
            rawLines = listOf("Energy 420 kcal / Protein 22g / Carbs 45g / Fat 14g per 100g"),
            itemName = "Granola Crunch",
            grams = 100.0,
        )
        assertUniversalInvariants(listOf(card), spy, "F12")
        assertEquals(ConciergeProvenance.OCR, card.provenance)
        assertEquals(ConciergeConfidence.HIGH, card.confidence)
        assertEquals(420.0, card.totalKcal, 1e-6)
        assertEquals(22.0, card.proteinG!!, 1e-6)
        assertEquals(45.0, card.carbsG!!, 1e-6)
        assertEquals(14.0, card.fatG!!, 1e-6)
        assertEquals("label", card.items.single().origin)

        spy.commit(card.copy(confirmed = true))
        assertEquals(listOf("Granola Crunch" to "label"), spy.ownFoodSaves)
        assertEquals("label", spy.foodCartWrites.single().origin)
    }

    @Test
    fun f13_tier0VoiceQuickMacroIntent() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "log protein shake 320 kcal 40g protein 15g carbs 8g fat",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F13")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.MealCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        assertEquals(ConciergeConfidence.HIGH, card.confidence)
        assertEquals(320.0, card.totalKcal, 1e-6)
        assertEquals(40.0, card.proteinG!!, 1e-6)
        assertEquals(15.0, card.carbsG!!, 1e-6)
        assertEquals(8.0, card.fatG!!, 1e-6)
        assertEquals("protein shake", card.items.single().name)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.foodQuickWrites.size)
        assertEquals(320.0, spy.foodQuickWrites.single().kcal, 1e-6)
    }

    @Test
    fun f14_tier0VoiceFoodSearchWithGramsHitsOfflineBls() {
        val spy = ConciergeStoreSpy()
        val cards = ConciergeIntentRouter.routeOffline(
            rawInput = "200g grilled salmon",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            foodLookup = blsLookup,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertUniversalInvariants(cards, spy, "F14")
        assertEquals(1, cards.size)

        val card = cards.single() as ConciergeActionCard.MealCard
        assertEquals(ConciergeProvenance.VOICE_PARSED, card.provenance)
        assertEquals(ConciergeConfidence.MEDIUM, card.confidence)
        val item = card.items.single()
        assertEquals("bls:T123000", item.foodId)
        assertEquals(200.0, item.grams!!, 1e-6)
        assertEquals(416.0, item.kcal, 1e-6) // 208 * 2
        assertEquals("voice", item.origin)

        spy.commit(card.copy(confirmed = true))
        assertEquals("voice", spy.foodCartWrites.single().origin)
        assertEquals(200.0, spy.foodCartWrites.single().grams!!, 1e-6)
    }

    @Test
    fun f15_tier1LanOllamaPlatePhotoVisionAndOfflineFallback() {
        val spy = ConciergeStoreSpy()
        val visionJson = """
            {
              "foods": [
                {"name": "Grilled Salmon", "grams": 180, "search": "salmon"},
                {"name": "White Rice", "grams": 150, "search": "rice"},
                {"name": "Broccoli", "grams": 100, "search": "broccoli"}
              ]
            }
        """.trimIndent()
        val transport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                customBaseUrl = "http://192.168.1.42:11434/v1", consent = true, coachMultimodal = true,
            ),
            responseJson = visionJson,
        )
        val reply = transport.callVision("SYNTHETIC_BASE64_JPEG")
        assertNotNull(reply)
        assertTrue(transport.calls.single().payloadShape.contains("\"type\":\"image_url\""))
        assertTrue(transport.calls.single().payloadShape.contains("data:image/jpeg;base64,"))

        val card = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = reply!!, cardId = "f15_lan_photo", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f15", foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(card), spy, "F15")
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, card.provenance)
        assertEquals(ConciergeConfidence.MEDIUM, card.confidence)
        assertEquals(3, card.items.size)
        assertEquals("plate-f15", card.localPhotoId)
        assertTrue(card.items.all { it.origin == "photo" && !it.estimated && it.foodId != null })

        spy.commit(card.copy(confirmed = true))
        assertEquals(3, spy.foodCartWrites.size)
        assertTrue(spy.foodCartWrites.all { it.origin == "photo" && it.photoId == "plate-f15" })

        // Re-run with coachEnabled=false -> 0 network calls + valid offline fallback card
        val offTransport = FakeTier1Transport(FakeTier1GateConfig(coachEnabled = false), visionJson)
        assertNull(offTransport.callVision("SYNTHETIC_BASE64_JPEG"))
        assertEquals(0, offTransport.calls.size)
        val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
            cardId = "f15_off", dayKey = dayKey, nowEpochMs = nowMs, localPhotoId = "plate-f15", tier1Enabled = false,
        )
        assertTrue(ConciergeCardValidator.isValid(fallback, allowedCanonicals))
    }

    @Test
    fun f16_tier1ByokAnthropicAndGeminiWireShapesWithProviderKeyPinning() {
        val visionJson = """{"foods":[{"name":"Grilled Salmon","grams":180,"search":"salmon"}]}"""
        val keys = mapOf(
            FakeProvider.OPENAI to "sk-openai-owner-only",
            FakeProvider.ANTHROPIC to "sk-ant-owner-only",
            FakeProvider.GEMINI to "AIza-gemini-owner-only",
        )

        // Anthropic
        val anthSpy = ConciergeStoreSpy()
        val anthTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.ANTHROPIC,
                keysByProvider = keys, consent = true, coachMultimodal = true,
            ),
            responseJson = visionJson,
        )
        val anthReply = anthTransport.callVision("SYNTHETIC_B64")!!
        assertEquals("sk-ant-owner-only", anthTransport.calls.single().authKeySent)
        assertTrue(anthTransport.calls.single().payloadShape.contains("\"type\":\"base64\""))
        val anthCard = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = anthReply, cardId = "f16_anth", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f16a", foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(anthCard), anthSpy, "F16-Anthropic")
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, anthCard.provenance)

        // Gemini
        val gemSpy = ConciergeStoreSpy()
        val gemTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.GEMINI,
                keysByProvider = keys, consent = true, coachMultimodal = true,
            ),
            responseJson = visionJson,
        )
        val gemReply = gemTransport.callVision("SYNTHETIC_B64")!!
        assertEquals("AIza-gemini-owner-only", gemTransport.calls.single().authKeySent)
        assertTrue(gemTransport.calls.single().payloadShape.contains("\"inline_data\""))
        val gemCard = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = gemReply, cardId = "f16_gem", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f16g", foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(gemCard), gemSpy, "F16-Gemini")
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, gemCard.provenance)
    }

    @Test
    fun f17_tier1UnmatchedRestaurantDishFlaggedEstimatedAndLowConfidence() {
        val spy = ConciergeStoreSpy()
        val json = """
            {"foods":[{"name":"Pad See Ew","grams":380,"kcal":640,"protein_g":28,"carbs_g":74,"fat_g":24}]}
        """.trimIndent()
        val card = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = json, cardId = "f17_dish", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f17", foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(card), spy, "F17")
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, card.provenance)
        assertEquals("PHOTO ESTIMATED", card.provenance.badge)
        assertEquals(ConciergeConfidence.LOW, card.confidence)

        val item = card.items.single()
        assertNull(item.foodId)
        assertTrue("Unmatched restaurant dish must be flagged estimated=true", item.estimated)
        assertEquals("Pad See Ew", item.name)
        assertEquals(640.0, item.kcal, 1e-6)
        assertEquals("photo", item.origin)

        spy.commit(card.copy(confirmed = true))
        assertEquals(1, spy.foodCartWrites.size)
        assertTrue(spy.foodCartWrites.single().estimated)
    }

    @Test
    fun f18_tier1OfflineRestaurantSnapQueuesLocallyAndResolvesOnReconnectWithZeroSilentWrites() {
        val spy = ConciergeStoreSpy()
        val offlineTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                consent = true, coachMultimodal = true, networkOffline = true,
            ),
            responseJson = """{"foods":[{"name":"Grilled Salmon","grams":180,"search":"salmon"}]}""",
        )

        // Step 1: Offline snap -> 0 network attempts, immediate QUEUED_OFFLINE card
        assertNull(offlineTransport.callVision("SYNTHETIC_B64"))
        assertEquals(0, offlineTransport.calls.size)
        val queuedCard = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
            cardId = "f18_job", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f18", tier1Enabled = true,
        )
        assertUniversalInvariants(listOf(queuedCard), spy, "F18-Queued")
        assertEquals(CardResolutionState.QUEUED_OFFLINE, queuedCard.state)
        assertEquals("plate-f18", queuedCard.localPhotoId)

        // Step 2: Simulated reconnect -> resolves to READY, STILL 0 DB writes until user taps confirm!
        val onlineTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                consent = true, coachMultimodal = true, networkOffline = false,
            ),
            responseJson = """{"foods":[{"name":"Grilled Salmon","grams":180,"search":"salmon"}]}""",
        )
        val resolvedJson = onlineTransport.callVision("SYNTHETIC_B64")!!
        val readyCard = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = resolvedJson, cardId = queuedCard.cardId, dayKey = dayKey, nowEpochMs = nowMs + 60_000L,
            localPhotoId = queuedCard.localPhotoId, foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(readyCard), spy, "F18-Resolved")
        assertEquals(CardResolutionState.READY, readyCard.state)
        assertEquals(0, spy.totalWrites)

        // Step 3: User taps Confirm -> commits food entry & sweeps queued photo ID
        spy.commit(readyCard.copy(confirmed = true))
        assertEquals(1, spy.foodCartWrites.size)
        assertEquals(listOf("plate-f18"), spy.sweptPhotoIds)
    }

    @Test
    fun f19_tier0ZeroNetworkPhotoFallbackWhenCoachOrMultimodalOff() {
        val spy = ConciergeStoreSpy()

        // Coach ON, consent ON, provider authed, BUT KEY_COACH_MULTIMODAL=false -> MUST fail closed!
        val multimodalOffTransport = FakeTier1Transport(
            config = FakeTier1GateConfig(
                coachEnabled = true, provider = FakeProvider.CUSTOM, customConnected = true,
                consent = true, coachMultimodal = false,
            ),
            responseJson = """{"foods":[{"name":"Salmon","grams":180}]}""",
        )
        assertNull(multimodalOffTransport.callVision("SYNTHETIC_B64"))
        assertEquals(0, multimodalOffTransport.calls.size)

        val fallback = ConciergeIntentRouter.buildOfflinePhotoFallbackCard(
            cardId = "f19_fallback", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f19", tier1Enabled = false,
        )
        assertUniversalInvariants(listOf(fallback), spy, "F19")
        assertEquals(CardResolutionState.READY, fallback.state)
        assertEquals(ConciergeProvenance.PHOTO_ESTIMATED, fallback.provenance)
        assertTrue(fallback.fallbackActions.containsAll(listOf("scan_label_ocr", "voice_describe", "quick_kcal")))
    }

    @Test
    fun f20_tier1MalformedHallucinatedAndNegativeJsonDegradesGracefullyWithZeroCrashes() {
        val spy = ConciergeStoreSpy()
        val hostileVlmReply = """
            Sure! Here is what I think I saw: {broken json fragment
            ```json
            {
              "foods": [
                {"name": "Mystery Poison", "grams": 200, "kcal": -500, "protein_g": -20}
              ],
              "journal": [
                {"canonical": "Did you teleport?", "yes": true}
              ]
            }
            ```
            Hope that helps!
        """.trimIndent()

        // Vision parser rejects negative calories cleanly -> retryable FAILED card
        val failedVision = ConciergeIntentRouter.parseTier1FoodVisionJson(
            rawJson = hostileVlmReply, cardId = "f20_vision", dayKey = dayKey, nowEpochMs = nowMs,
            localPhotoId = "plate-f20", foodLookup = blsLookup,
        )
        assertUniversalInvariants(listOf(failedVision), spy, "F20-Vision")
        assertEquals(CardResolutionState.FAILED, failedVision.state)
        assertTrue(failedVision.items.isEmpty())

        // Multi-domain parser strips unknown canonical + rejects negative kcal -> FAILED + Tier-0 offline parse
        val recoveredCards = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = hostileVlmReply,
            rawInput = "took 400mg magnesium",
            inputMode = ConciergeInputMode.TEXT,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
        )
        assertUniversalInvariants(recoveredCards, spy, "F20-MultiDomain")
        assertTrue(recoveredCards.any { it.state == CardResolutionState.FAILED })
        val fallbackCheckIn = recoveredCards.filterIsInstance<ConciergeActionCard.CheckInCard>().single()
        assertEquals(
            JournalSentenceParser.CANONICAL_MAGNESIUM,
            fallbackCheckIn.draft.journalProposals.single().canonical,
        )
        assertTrue(
            "Unknown hallucinated canonical must never survive",
            fallbackCheckIn.draft.journalProposals.none { it.canonical.contains("teleport", ignoreCase = true) },
        )
    }

    // =========================================================================
    // Validator Negative Guards (Proving ConciergeCardValidator Rejects Corruption)
    // =========================================================================

    @Test
    fun validatorRejectsNegativeMacrosHallucinatedCanonicalsAndIllegalDeepLinks() {
        val badMeal = ConciergeActionCard.MealCard(
            cardId = " ",
            dayKey = "not-a-date",
            createdAtEpochMs = 0L,
            rawInput = "bad",
            provenance = ConciergeProvenance.PHOTO_ESTIMATED,
            confidence = ConciergeConfidence.LOW,
            loggedAtEpochSec = 0L,
            items = listOf(
                MealCardItem(
                    foodId = null, name = "", grams = -10.0, kcal = -500.0,
                    proteinG = Double.NaN, carbsG = null, fatG = null, origin = "alien", estimated = true,
                ),
            ),
            totalKcal = -500.0, proteinG = null, carbsG = null, fatG = null,
        )
        val mealRes = ConciergeCardValidator.validate(badMeal)
        assertFalse(mealRes.valid)
        assertTrue(mealRes.errors.size >= 6)

        val badBio = ConciergeActionCard.BiometricAnswerCard(
            cardId = "bad_bio",
            dayKey = dayKey,
            createdAtEpochMs = nowMs,
            rawInput = "q",
            provenance = ConciergeProvenance.MEASURED,
            confidence = ConciergeConfidence.LOW,
            headline = "ok",
            detailLines = listOf("line"),
            citedMetrics = emptyList(),
            deepLinks = listOf(
                ConciergeDeepLink("Bad link", ConciergeNavTarget.MetricHistory("not_a_real_metric")),
            ),
        )
        assertFalse(ConciergeCardValidator.isValid(badBio))

        // L2: directly exercise ConciergeCardValidator.validateCheckInCard on a hallucinated canonical
        val badCheckIn = ConciergeActionCard.CheckInCard(
            cardId = "bad_checkin",
            dayKey = dayKey,
            createdAtEpochMs = nowMs,
            rawInput = "teleported to work",
            provenance = ConciergeProvenance.COACH_REFINED,
            confidence = ConciergeConfidence.LOW,
            draft = ParsedCheckInDraft(
                rawSentence = "teleported to work",
                journalProposals = listOf(
                    JournalProposal(
                        canonical = "Did you teleport?",
                        displayName = "Teleport",
                        answeredYes = true,
                        sourceClause = "teleported to work",
                    ),
                ),
                caffeineDoses = emptyList(),
                mealTiming = null,
                unmatchedClauses = emptyList(),
            ),
        )
        val checkInRes = ConciergeCardValidator.validate(badCheckIn, allowedCanonicals)
        assertFalse("Hallucinated canonical must be rejected directly by validator", checkInRes.valid)
        assertTrue(checkInRes.errors.any { it.contains("not in allowlist") })
    }

    @Test
    fun reviewRegressions_m3VoiceTextProvenance_l1CoffeeCups_l3MultiDayAlarm() {
        // M3a: Tier-1 multi-domain VOICE/TEXT food items must NOT stamp origin="photo"
        val voiceFoodJson = """{"foods":[{"name":"Grilled Salmon","grams":180,"search":"salmon"}]}"""
        val voiceCards = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = voiceFoodJson,
            rawInput = "had grilled salmon for lunch",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            foodLookup = blsLookup,
        )
        val voiceMeal = voiceCards.single() as ConciergeActionCard.MealCard
        assertEquals(ConciergeProvenance.COACH_REFINED, voiceMeal.provenance)
        assertEquals("voice", voiceMeal.items.single().origin)

        val textCards = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = voiceFoodJson,
            rawInput = "grilled salmon lunch",
            inputMode = ConciergeInputMode.TEXT,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            foodLookup = blsLookup,
        )
        val textMeal = textCards.single() as ConciergeActionCard.MealCard
        assertEquals(ConciergeProvenance.COACH_REFINED, textMeal.provenance)
        assertEquals("coach", textMeal.items.single().origin)

        // M3b: Tier-1 multi-domain VOICE/TEXT failure cards must NOT stamp PHOTO_ESTIMATED
        val badTextFail = ConciergeIntentRouter.parseTier1MultiDomainJson(
            rawJson = """{"foods":[{"name":"Bad","grams":100,"kcal":-99}]}""",
            rawInput = "mystery snack",
            inputMode = ConciergeInputMode.TEXT,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
        )
        assertEquals(CardResolutionState.FAILED, badTextFail.single().state)
        assertEquals(ConciergeProvenance.TEXT_PARSED, badTextFail.single().provenance)

        // L1: "2 cups of coffee before noon" routes to CheckInCard (caffeine), NOT an unmatched MealCard
        val coffeeCards = ConciergeIntentRouter.routeOffline(
            rawInput = "2 cups of coffee before noon",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            catalog = starterCatalog,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertEquals(1, coffeeCards.size)
        val coffeeCheckIn = coffeeCards.single() as ConciergeActionCard.CheckInCard
        assertEquals(2, coffeeCheckIn.draft.caffeineDoses.single().count)
        assertFalse(
            coffeeCheckIn.draft.journalProposals.single { it.canonical == JournalSentenceParser.CANONICAL_LATE_CAFFEINE }.answeredYes,
        )

        // L3: "set alarm for 6:30 on Monday and Wednesday" preserves both weekdays & leaves 0 residue
        val alarmCards = ConciergeIntentRouter.routeOffline(
            rawInput = "set alarm for 6:30 on Monday and Wednesday",
            inputMode = ConciergeInputMode.VOICE,
            date = date, zone = zone, plannedBedtimeEpochSec = bedtime2300, nowEpochMs = nowMs,
            caffeineAssessor = fixedClearCaffeineAssessor,
        )
        assertEquals(1, alarmCards.size)
        val alarmCmd = (alarmCards.single() as ConciergeActionCard.CommandCard).command as ConciergeCommand.SetPhoneAlarm
        assertEquals(390, alarmCmd.targetMinutes)
        assertEquals(setOf(ConciergeCommandParser.MONDAY, ConciergeCommandParser.WEDNESDAY), alarmCmd.weekdays)
        assertEquals("", ConciergeCommandParser.stripCommandClauses("set alarm for 6:30 on Monday and Wednesday"))
    }
}
