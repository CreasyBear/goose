package com.noop.ui.goose


import com.noop.ui.GooseRoute
import com.noop.ui.decodeRoute
import com.noop.ui.device.formatBriefMinutesClock
import com.noop.ui.displayName
import com.noop.ui.encodeRoute
import com.noop.ui.nutrition.FoodEnergySegment
import com.noop.ui.today.CoachLanPreset
import com.noop.ui.today.buildCoachChartTracePoints
import com.noop.ui.today.buildJournalImpactAskCoachSummary
import com.noop.ui.today.buildRecoveryAskCoachSummary
import com.noop.ui.today.canOfferJournalCoachRefinement
import com.noop.ui.today.formatCoachStatusSubtitle
import com.noop.ui.today.formatEvidenceSummary
import com.noop.ui.today.hasProviderKey
import com.noop.ui.today.isAllowedCustomCoachUrl
import com.noop.ui.today.isCoachConfigured
import com.noop.ui.today.parseCoachJournalRefinementJson
import android.app.Application
import android.content.Context
import com.noop.ai.AiKeyStore
import com.noop.ai.AiProvider
import com.noop.biohack.JournalProposalOrigin
import com.noop.core.CoreCoach
import com.noop.data.SecurePrefs
import com.noop.prefs.NoopPrefs
import com.noop.ui.CoachBriefSettings
import com.noop.ui.CoachTodayPrefs
import com.noop.ui.CoachViewModel
import com.noop.ui.normJournalKey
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
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import com.noop.ui.today.buildLanPresetUrl
import com.noop.ui.today.buildSleepAskCoachSummary
import com.noop.ui.today.canOfferContextualAskCoach
import com.noop.ui.today.isTodayCoachStripVisible
import com.noop.ui.today.resolveTodayCoachStripDisplay

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseCoachUiLogicTest {

    private fun ctx(): Context = RuntimeEnvironment.getApplication()

    @Before
    fun setUp() {
        val cache = SecurePrefs::class.java.getDeclaredField("cache").apply { isAccessible = true }
            .get(SecurePrefs) as ConcurrentHashMap<String, android.content.SharedPreferences>
        cache["noop_ai_secure_prefs"] = ctx().getSharedPreferences("test_goose_coach_ai_prefs", Context.MODE_PRIVATE)
        cache["noop_ai_secure_prefs"]?.edit()?.clear()?.commit()
        NoopPrefs.of(ctx()).edit().clear().commit()
        ctx().getSharedPreferences("noop_coach_brief", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test
    fun allFourFailClosedFreshInstallGatesDefaultToOff() {
        val c = ctx()
        NoopPrefs.migrateCoachEnabledDefault(c)

        assertFalse("Gate 1: coachEnabled must default false", NoopPrefs.coachEnabled(c))
        assertFalse("Gate 2: hasKey must default false", AiKeyStore.hasKey(c))
        assertFalse("Gate 2b: customConnected must default false", AiKeyStore.readCustomConnected(c))
        assertFalse("Gate 3: readConsent must default false", AiKeyStore.readConsent(c))
        assertFalse("Gate 4: CoachBriefSettings.enabled must default false", CoachBriefSettings.from(c).enabled)

        assertFalse(
            "Today coach strip must stay hidden on fresh install",
            isTodayCoachStripVisible(
                coachEnabled = NoopPrefs.coachEnabled(c),
                uiShown = CoachTodayPrefs.shown(c),
                bannerEnabled = CoachTodayPrefs.banner(c),
            ),
        )
        assertFalse(
            "Journal Tier-2 Coach refinement must be off on fresh install",
            canOfferJournalCoachRefinement(
                coachEnabled = NoopPrefs.coachEnabled(c),
                consentGranted = AiKeyStore.readConsent(c),
                configured = isCoachConfigured(
                    provider = AiKeyStore.readProvider(c),
                    hasKey = AiKeyStore.hasKey(c),
                    customConnected = AiKeyStore.readCustomConnected(c),
                ),
            ),
        )
    }

    @Test
    fun todayCoachStripVisibilityGateRequiresAllThreeFlags() {
        assertFalse(isTodayCoachStripVisible(coachEnabled = false, uiShown = true, bannerEnabled = true))
        assertFalse(isTodayCoachStripVisible(coachEnabled = true, uiShown = false, bannerEnabled = true))
        assertFalse(isTodayCoachStripVisible(coachEnabled = true, uiShown = true, bannerEnabled = false))
        assertTrue(isTodayCoachStripVisible(coachEnabled = true, uiShown = true, bannerEnabled = true))
    }

    @Test
    fun todayCoachStripDisplayPrioritizesMorningBriefOverLocalCard() {
        val card = CoreCoach.TodayCard(
            overline = "COACH",
            greeting = "Good morning",
            detail = "HRV up 8% vs 7d baseline",
            badge = "PRIMED",
            intro = "",
            ask = "",
            cancel = "",
            title = "Coach",
        )
        val note = CoreCoach.Note(
            id = "n1",
            date = 1_700_000_000L,
            origin = "brief",
            kicker = null,
            headline = "Charge 82% — cleared for threshold session",
            body = "Full body",
            workoutId = null,
            basis = null,
            replies = emptyList(),
            followUps = emptyList(),
            read = emptyList(),
        )

        val fromNote = resolveTodayCoachStripDisplay(note, "Stored brief", card, unseen = true)
        assertNotNull(fromNote)
        assertEquals("Coach · Morning brief", fromNote!!.overline)
        assertEquals("Charge 82% — cleared for threshold session", fromNote.headline)
        assertTrue(fromNote.unseen)

        val fromBrief = resolveTodayCoachStripDisplay(null, "Readiness 76%\nKeep Zone 2 today", card, unseen = false)
        assertEquals("Coach · Morning brief", fromBrief!!.overline)
        assertEquals("Readiness 76%", fromBrief.headline)
        assertFalse(fromBrief.unseen)

        val fromCard = resolveTodayCoachStripDisplay(null, null, card, unseen = false)
        assertEquals("Private Coach", fromCard!!.overline)
        assertEquals("HRV up 8% vs 7d baseline", fromCard.headline)
    }

    @Test
    fun lanUrlPresetsAndCustomUrlGuardAllowPrivateLanAndRejectPublicCleartext() {
        assertEquals("http://localhost:11434/v1", CoachLanPreset.OLLAMA_LOCAL.baseUrl)
        assertEquals("http://localhost:1234/v1", CoachLanPreset.LM_STUDIO_LOCAL.baseUrl)
        assertEquals("http://192.168.1.42:11434/v1", buildLanPresetUrl("192.168.1.42", 11434))
        assertEquals("http://mac-studio.local:1234/v1", buildLanPresetUrl("http://mac-studio.local:9999/api", 1234))

        assertTrue(isAllowedCustomCoachUrl("http://localhost:11434/v1"))
        assertTrue(isAllowedCustomCoachUrl("http://127.0.0.1:1234/v1"))
        assertTrue(isAllowedCustomCoachUrl("http://192.168.1.42:11434/v1"))
        assertTrue(isAllowedCustomCoachUrl("http://10.0.0.5:11434/v1"))
        assertTrue(isAllowedCustomCoachUrl("http://macbook.local:11434/v1"))
        assertTrue(isAllowedCustomCoachUrl("https://llm.example.com/v1"))

        assertFalse(isAllowedCustomCoachUrl(""))
        assertFalse(isAllowedCustomCoachUrl("http://api.openai.com/v1"))
        assertFalse(isAllowedCustomCoachUrl("http://8.8.8.8:11434/v1"))
        assertFalse(isAllowedCustomCoachUrl("ftp://192.168.1.42/v1"))
    }

    @Test
    fun gooseRoutesRoundTripCoachCoachSettingsAndFoodEnergy() {
        val coachEncoded = encodeRoute(GooseRoute.Coach)
        assertEquals("coach", coachEncoded)
        assertEquals(GooseRoute.Coach, decodeRoute(coachEncoded!!, emptyList()))

        val settingsEncoded = encodeRoute(GooseRoute.CoachSettings)
        assertEquals("coach_settings", settingsEncoded)
        assertEquals(GooseRoute.CoachSettings, decodeRoute(settingsEncoded!!, emptyList()))

        for (seg in FoodEnergySegment.entries) {
            val route = GooseRoute.FoodEnergy(seg)
            val encoded = encodeRoute(route)
            assertEquals("food_energy\u001F${seg.name}", encoded)
            assertEquals(route, decodeRoute(encoded!!, emptyList()))
        }

        // Unknown FoodEnergy segment falls back safely to LOG
        assertEquals(
            GooseRoute.FoodEnergy(FoodEnergySegment.LOG),
            decodeRoute("food_energy\u001FUNKNOWN_SEG", emptyList()),
        )
    }

    @Test
    fun statusSubtitleReflectsOffLocalLanAndCloudProviders() {
        assertEquals("Off", formatCoachStatusSubtitle(false, AiProvider.ANTHROPIC, false, true))
        assertEquals("Local LAN", formatCoachStatusSubtitle(true, AiProvider.CUSTOM, customConnected = true, hasKey = false))
        assertEquals("Local LAN · Setup", formatCoachStatusSubtitle(true, AiProvider.CUSTOM, customConnected = false, hasKey = false))
        assertEquals("Anthropic", formatCoachStatusSubtitle(true, AiProvider.ANTHROPIC, customConnected = false, hasKey = true))
        assertEquals("OpenAI · Setup", formatCoachStatusSubtitle(true, AiProvider.OPENAI, customConnected = false, hasKey = false))
    }

    @Test
    fun parseCoachJournalRefinementJsonFiltersToCatalogAndTagsCoachOrigin() {
        val catalog = listOf(
            "Did you drink any alcohol?",
            "Did you take magnesium?",
            "Did you feel stressed?",
        )
        val raw = """
            ```json
            [
              {"canonical": "Did you take magnesium?", "yes": true, "numeric": 400.0, "note": "glycinate"},
              {"canonical": "did you drink any alcohol?", "yes": false, "numeric": 2.0, "note": "none"},
              {"canonical": "Invented unknown question?", "yes": true, "numeric": null, "note": "hallucinated"}
            ]
            ```
        """.trimIndent()

        val displayNames = mapOf(
            normJournalKey("Did you take magnesium?") to "Magnesium",
            normJournalKey("Did you drink any alcohol?") to "Alcohol",
        )
        val parsed = parseCoachJournalRefinementJson(raw, catalog, displayNames)
        assertEquals(2, parsed.size)
        assertEquals("Did you take magnesium?", parsed[0].canonical)
        assertEquals("Magnesium", parsed[0].displayName)
        assertTrue(parsed[0].answeredYes)
        assertEquals(400.0, parsed[0].numericValue!!, 1e-6)
        assertEquals("glycinate", parsed[0].noteSnippet)
        assertEquals(JournalProposalOrigin.COACH, parsed[0].origin)

        assertEquals("Did you drink any alcohol?", parsed[1].canonical)
        assertEquals("Alcohol", parsed[1].displayName)
        assertFalse(parsed[1].answeredYes)
        assertNull("Numeric value must be cleared when yes == false", parsed[1].numericValue)
        assertEquals(JournalProposalOrigin.COACH, parsed[1].origin)

        assertTrue(parseCoachJournalRefinementJson("not json at all", catalog).isEmpty())
    }

    @Test
    fun providerKeyCheckIsStrictlyProviderScoped() {
        val c = ctx()
        AiKeyStore.saveProvider(c, AiProvider.ANTHROPIC)
        AiKeyStore.save(c, "sk-ant-test-key", owner = AiProvider.ANTHROPIC)

        assertTrue(hasProviderKey(c, AiProvider.ANTHROPIC))
        assertFalse(hasProviderKey(c, AiProvider.OPENAI))
        assertFalse(hasProviderKey(c, AiProvider.GEMINI))
        assertFalse(hasProviderKey(c, AiProvider.CUSTOM))
    }

    @Test
    fun contextualAskCoachSummariesEvidenceChartAndWriteToolDetectionWork() {
        assertTrue(canOfferContextualAskCoach(coachEnabled = true, consentGranted = true, configured = true, cardAllowed = true))
        assertFalse(canOfferContextualAskCoach(coachEnabled = false, consentGranted = true, configured = true, cardAllowed = true))
        assertFalse(canOfferContextualAskCoach(coachEnabled = true, consentGranted = false, configured = true, cardAllowed = true))
        assertFalse(canOfferContextualAskCoach(coachEnabled = true, consentGranted = true, configured = false, cardAllowed = true))
        assertFalse(canOfferContextualAskCoach(coachEnabled = true, consentGranted = true, configured = true, cardAllowed = false))

        assertEquals(
            "Grounded in 3 sources · Biometrics · Sleep · Journal",
            formatEvidenceSummary(listOf("Biometrics", "Sleep", "Journal")),
        )
        assertEquals(
            "Grounded in 1 source · Sleep",
            formatEvidenceSummary(listOf("Sleep")),
        )

        val trace = buildCoachChartTracePoints(listOf(100.0 to 50.0, 200.0 to 65.0, 300.0 to 60.0))
        assertEquals(3, trace.size)
        assertEquals(0f, trace[0].first, 1e-6f)
        assertEquals(0.5f, trace[1].first, 1e-6f)
        assertEquals(1f, trace[2].first, 1e-6f)

        assertEquals("07:00", formatBriefMinutesClock(7 * 60))
        assertEquals("23:30", formatBriefMinutesClock(23 * 60 + 30))

        // H1: SwiftCore localized evidenceTitle strings + raw tool IDs + negative control
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Journal")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Weigh-in")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Caffeine log")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Lab book")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Biometrics", "log_journal")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("log_weight")))
        assertTrue(CoachViewModel.hasWriteToolEvidence(listOf("Logged journal")))
        assertFalse("Sensitive journal is read-only and must not match", CoachViewModel.hasWriteToolEvidence(listOf("Sensitive journal")))
        assertFalse(CoachViewModel.hasWriteToolEvidence(listOf("Biometrics", "Sleep")))

        val sleepSummary = buildSleepAskCoachSummary("2026-11-28", 88.0, 450.0, 490.0, 95.0, 105.0, 250.0, 40.0, 92.0, 68.0, 51)
        assertTrue(sleepSummary.contains("Sleep performance 88%"))
        assertTrue(sleepSummary.contains("Overnight HRV 68 ms"))

        val recSummary = buildRecoveryAskCoachSummary("2026-11-28", 74.0, 64.0, 60.0, 52, 54.0, 14.2, 88.0, listOf("HRV: 64 ms (+4 pts)"))
        assertTrue(recSummary.contains("Recovery 74%"))
        assertTrue(recSummary.contains("HRV 64 ms (7d 60 ms)"))

        val impactSummary = buildJournalImpactAskCoachSummary("Magnesium", "HRV (ms)", 6.4, 2.1, 10.8, 18, 24, 1, true, "observational")
        assertTrue(impactSummary.contains("Effect +6.4"))
        assertTrue(impactSummary.contains("18Y / 24N"))
        assertTrue(impactSummary.contains("Statistically clear after multiple-comparison check"))
    }

    @Test
    fun gooseRootDoesNotInstantiateCoachViewModelOnLaunch() {
        val candidateDirs = listOf(
            File("src/main/java/com/noop/ui/GooseRoot.kt"),
            File("app/src/main/java/com/noop/ui/GooseRoot.kt"),
            File("android/app/src/main/java/com/noop/ui/GooseRoot.kt"),
            File("noop-android/android/app/src/main/java/com/noop/ui/GooseRoot.kt"),
        )
        val rootFile = candidateDirs.firstOrNull { it.isFile }
        assertNotNull("Unable to locate GooseRoot.kt", rootFile)
        val text = rootFile!!.readText(Charsets.UTF_8)
        assertFalse(
            "GooseRoot must not eagerly instantiate CoachViewModel on launch",
            text.contains("CoachViewModel"),
        )
    }
}
