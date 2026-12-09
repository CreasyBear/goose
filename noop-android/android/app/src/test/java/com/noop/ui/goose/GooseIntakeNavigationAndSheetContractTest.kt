package com.noop.ui.goose


import com.noop.ui.today.GooseQuickAction
import com.noop.ui.today.resolveDefaultCaptureEpochSec
import com.noop.ui.biohack.*

import com.noop.biohack.InMemoryBiohackStore
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkPresetMode
import com.noop.core.CoreFood
import com.noop.prefs.NoopPrefs
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset
import com.noop.ui.today.GooseQuickActionDisposition
import com.noop.ui.today.resolveGooseQuickActionDisposition

/**
 * Contract test suite proving `INV-INT-01`, `INV-INT-02`, `INV-INT-03`, `INV-INT-08`, and
 * Lane C token/copy/density invariants across `GooseActionFlows`, `GooseIntakeCaptureSheet`,
 * `GooseIntakeStagingState`, and `GoosePkDoseSheet`.
 */
class GooseIntakeNavigationAndSheetContractTest {

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose directory"
        }
    }

    @Test
    fun invInt01_plusMenuCaptureVerbsOpenInPlaceModalSheetWithoutPushingAnalyticsRoute() {
        val doseDisp = resolveGooseQuickActionDisposition(GooseQuickAction.LogDoseBodyLoad)
        assertEquals(
            GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.DOSE_AND_STACK),
            doseDisp,
        )

        val mealDisp = resolveGooseQuickActionDisposition(GooseQuickAction.LogMeal)
        assertEquals(
            GooseQuickActionDisposition.OpenInPlaceIntakeCapture(GooseIntakeCaptureTab.FOOD_AND_DRINK),
            mealDisp,
        )

        // Non-intake actions remain cleanly delegated to host
        assertEquals(
            GooseQuickActionDisposition.DelegateToHost(GooseQuickAction.StartActivity),
            resolveGooseQuickActionDisposition(GooseQuickAction.StartActivity),
        )
        assertEquals(
            GooseQuickActionDisposition.DelegateToHost(GooseQuickAction.AddNap),
            resolveGooseQuickActionDisposition(GooseQuickAction.AddNap),
        )

        // Verify QuickLogSheet wires IntakeCaptureSheet + UndoReceiptPrompt in-place
        val gooseDir = locateGooseDir()
        val actionFlowsSrc = File(requireNotNull(gooseDir.parentFile), "today/QuickLogSheet.kt").readText(Charsets.UTF_8)
        assertTrue(
            "GooseActionSheet must render IntakeCaptureSheet in-place",
            actionFlowsSrc.contains("IntakeCaptureSheet("),
        )
        assertTrue(
            "GooseActionSheet must render 5s UndoReceiptPrompt after commit",
            actionFlowsSrc.contains("UndoReceiptPrompt("),
        )
        assertTrue(
            "GooseActionSheet must label the dose capture verb cleanly as Log Dose / Stack",
            actionFlowsSrc.contains("\"Log Dose / Stack\""),
        )
    }

    @Test
    fun invInt08_defaultSheetOpenAlwaysRespectsMaxTwelveVisibleControls() {
        for (tab in GooseIntakeCaptureTab.entries) {
            for (due in 0..5) {
                for (cabinet in listOf(0, 2, 6, 12, 20)) {
                    for (recents in listOf(0, 3, 6, 15)) {
                        for (habit in listOf(false, true)) {
                            for (analyticsLink in listOf(false, true)) {
                                val budget = computeDefaultControlBudget(
                                    tab = tab,
                                    dueScheduleCount = due,
                                    cabinetItemCount = cabinet,
                                    foodRecentCount = recents,
                                    hasAsUsualHabit = habit,
                                    hasAnalyticsLink = analyticsLink,
                                )
                                assertTrue(
                                    "INV-INT-08 violated for tab=$tab due=$due cab=$cabinet rec=$recents habit=$habit link=$analyticsLink: total=${budget.totalVisibleControls}",
                                    budget.totalVisibleControls <= IntakeCaptureDensityContract.MAX_DEFAULT_OPEN_CONTROLS,
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    @Test
    fun invInt08_reconstitutionMathAppearsStrictlyOnInjectableOrVialItemsOnly() {
        // Injectable SC GLP-1s show reconstitution math
        assertTrue(isInjectableOrVialCompound(PkCompoundCatalog.TIRZEPATIDE_SC))
        assertTrue(isInjectableOrVialCompound(PkCompoundCatalog.SEMAGLUTIDE_SC))

        // Oral supplements and oral GLP-1 must NOT show reconstitution math unless user saved a vial preset
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.CAFFEINE))
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.L_THEANINE))
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.CREATINE_MONOHYDRATE))
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.MAGNESIUM_GLYCINATE))
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.SEMAGLUTIDE_ORAL))

        // Explicit vial preset unlocks reconstitution math for that compound only
        val customVialPreset = PkPreset(
            id = "p_custom_vial",
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            label = "Custom Vial",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 100.0,
            diluentMl = 2.0,
            defaultCountOrDose = 10.0,
            unit = DoseUnit.MG,
        )
        assertTrue(isInjectableOrVialCompound(PkCompoundCatalog.L_THEANINE, listOf(customVialPreset)))
        assertFalse(isInjectableOrVialCompound(PkCompoundCatalog.CAFFEINE, listOf(customVialPreset)))
    }

    @Test
    fun invInt07_08_myCabinetBuildsCalmBoundedPersonalShelfWithoutDumpingFullCatalog() {
        // Brand-new wearer gets calm 6-item starter shelf (<= 6 items, never 443!)
        val starter = buildMyCabinetDoseOptions(
            allCompounds = PkCompoundCatalog.ALL,
            savedPresets = emptyList(),
            recentCompoundIds = emptySet(),
            inventoryByCompoundId = emptyMap(),
        )
        assertEquals(6, starter.size)
        assertTrue(starter.none { it.spec.id == PkCompoundCatalog.TIRZEPATIDE_SC.id })

        // Wearer with saved preset + recent compounds sees their personal items prioritized
        val savedPreset = PkPreset(
            id = "p_tirz",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            label = "Tirz 2.5mg · 50u",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 10.0,
            diluentMl = 2.0,
            defaultCountOrDose = 2.5,
            unit = DoseUnit.MG,
        )
        val personal = buildMyCabinetDoseOptions(
            allCompounds = PkCompoundCatalog.ALL,
            savedPresets = listOf(savedPreset),
            recentCompoundIds = setOf(PkCompoundCatalog.CAFFEINE.id, PkCompoundCatalog.L_THEANINE.id),
            inventoryByCompoundId = emptyMap(),
            maxItems = 5,
        )
        assertEquals(3, personal.size)
        assertEquals("Tirz 2.5mg · 50u", personal.first().label)
        assertTrue(personal.first().stagedDose.isInjectableOrVial)
    }

    @Test
    fun laneCSourcesPassTokenCopyDiscardGuardAndConciergeFlagContracts() {
        val gooseDir = locateGooseDir()
        val laneCFiles = listOf(
            "GooseIntakeStagingState.kt",
            "GooseIntakeCaptureSheet.kt",
            "GoosePkDoseSheet.kt",
        )
        val forbidden = listOf(
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bColor\s*\(\s*0[xX]"""),
            Regex("""\bColor\.(White|Black|Red|Green|Blue|Yellow|Gray)\b"""),
            Regex("""\bfontSize\s*=\s*[^\n,]*\.sp\b"""),
        )
        for (name in laneCFiles) {
            val src = waveDSource(gooseDir, name)
            for (rx in forbidden) {
                assertFalse("Guard violation in $name matching '${rx.pattern}'", rx.containsMatchIn(src))
            }
            assertFalse("$name must use runCatchingCancellable, never bare runCatching(", src.contains("runCatching("))
            assertFalse("$name must use runCatchingCancellable, never bare runCatching {", src.contains("runCatching {"))
        }

        val captureSrc = waveDSource(gooseDir, "GooseIntakeCaptureSheet.kt")
        assertTrue("Capture sheet must confirm discard when staging tray is non-empty", captureSrc.contains("IntakeDiscardConfirmPrompt("))
        assertTrue("Capture sheet must show arithmetic disclaimer on reconstitution math", captureSrc.contains("PkReconstitutionMath.ARITHMETIC_DISCLAIMER"))
        assertTrue("Capture sheet must embed shared IntakeStagingHost", captureSrc.contains("IntakeStagingHost("))

        val stagingSrc = waveDSource(gooseDir, "GooseIntakeStagingState.kt")
        assertTrue("Commit executor must eagerly invoke PkFoodSyncEngine.reconcileDay", stagingSrc.contains("PkFoodSyncEngine.reconcileDay("))
        assertTrue("Undo window must default to 5_000L ms", stagingSrc.contains("const val UNDO_WINDOW_MS: Long = 5_000L"))

        // Verify KEY_CONCIERGE_COMPOSER remains defined & default-OFF untouched
        assertEquals("goose.conciergeComposerEnabled", NoopPrefs.KEY_CONCIERGE_COMPOSER)
        val prefsFile = File(requireNotNull(gooseDir.parentFile?.parentFile), "prefs/NoopPrefs.kt")
        assertTrue("Expected NoopPrefs.kt to exist", prefsFile.isFile)
        val prefsSrc = prefsFile.readText(Charsets.UTF_8)
        assertTrue(
            "KEY_CONCIERGE_COMPOSER must remain default-OFF (false)",
            prefsSrc.contains("getBoolean(KEY_CONCIERGE_COMPOSER, false)"),
        )
    }

    @Test
    fun p1_1_gooseRootThreadsSelectedDateIntoGooseActionSheetAndHistoricalIntakeLogsToThatDay() = runBlocking {
        val gooseDir = locateGooseDir()
        val uiDir = requireNotNull(gooseDir.parentFile)
        val rootSrc = File(uiDir, "GooseRoot.kt").readText(Charsets.UTF_8)
        val actionSheetCall = Regex("""GooseActionSheet\s*\(([\s\S]*?)\)""").find(rootSrc)?.groupValues?.get(1).orEmpty()
        assertTrue(
            "P1-1: GooseRoot must pass selectedDate = selectedDate into GooseActionSheet",
            actionSheetCall.contains("selectedDate = selectedDate"),
        )

        val quickLogSrc = File(uiDir, "today/QuickLogSheet.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-1: GooseActionSheet must forward selectedDate into IntakeCaptureSheet",
            quickLogSrc.contains("IntakeCaptureSheet(\n            selectedDate = date,") &&
                quickLogSrc.contains("intakeCaptureSlot(\n                selectedDate,"),
        )

        // Behavioral verification: historical selectedDate preserves wall-clock time-of-day (never clamping to 23:59:59)
        // and commits strictly inside that historical day's bounds.
        val historicalDate = LocalDate.of(2026, 11, 15)
        val zone = ZoneOffset.UTC
        val histStart = historicalDate.atStartOfDay(zone).toEpochSecond()
        val histEnd = historicalDate.plusDays(1).atStartOfDay(zone).toEpochSecond() - 1L
        val morningNow = LocalDate.of(2026, 12, 2).atTime(9, 15).toInstant(zone)
        val takenAtSec = resolveDefaultCaptureEpochSec(historicalDate, morningNow, zone)
        assertTrue("Resolved timestamp must fall inside historical day bounds", takenAtSec in histStart..histEnd)
        assertEquals(historicalDate.atTime(9, 15).toEpochSecond(zone), takenAtSec)

        val store = InMemoryBiohackStore()
        val staging = IntakeStagingReducer.toggleStage(
            state = IntakeStagingState.Empty,
            item = StagedIntakeItem.Dose(
                key = "dose:caffeine",
                compoundSpec = PkCompoundCatalog.CAFFEINE,
                label = PkCompoundCatalog.CAFFEINE.name,
                quantity = DoseQuantity(100.0, DoseUnit.MG),
            ),
            takenAtEpochSec = takenAtSec,
        ) as IntakeStagingState.Staging
        val receipt = IntakeCommitExecutor.commit(
            items = staging.items,
            takenAtEpochSec = staging.takenAtEpochSec,
            dayKey = historicalDate.toString(),
            mealSlot = staging.mealSlot,
            biohackStore = store,
            foodBackend = object : IntakeFoodBackend {
                override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
                override fun logQuick(name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?, atEpochSec: Long, mealSlot: String?, origin: String) = emptyList<CoreFood.Entry>()
                override fun deleteEntries(ids: List<String>) = emptyList<CoreFood.Entry>()
                override fun entriesForDay(dayKey: String) = emptyList<CoreFood.Entry>()
            },
            zone = zone,
        )
        assertEquals("Commit receipt must record 1 inserted dose", 1, receipt.insertedDoseIds.size)
        val saved = store.dosesForWindow(histStart, histEnd)
        assertEquals("Historical day must hold the committed dose", 1, saved.size)
        assertEquals(takenAtSec, saved.first().takenAtEpochSec)
    }

    @Test
    fun p1_2_unifiedFullScreenDialogHostsFoodAndDoseLoggersAndKeepsScanVoiceReachable() {
        val gooseDir = locateGooseDir()
        val captureSrc = waveDSource(gooseDir, "GooseIntakeCaptureSheet.kt")
        assertTrue(
            "GooseIntakeCaptureSheet must host edge-to-edge full-screen Dialog",
            captureSrc.contains("DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)"),
        )
        assertTrue(
            "GooseIntakeCaptureSheet must delegate FOOD_AND_DRINK to FoodLoggerScreen",
            captureSrc.contains("FoodLoggerScreen("),
        )
        assertTrue(
            "GooseIntakeCaptureSheet must delegate DOSE_AND_STACK to DoseLoggerScreen",
            captureSrc.contains("DoseLoggerScreen("),
        )
        assertFalse(
            "P1-2: SCAN › must not be trapped in an else-if branch behind AS USUAL habit",
            captureSrc.contains("else if (onOpenFullFoodScanner != null)"),
        )
        assertTrue(
            "P1-2: SCAN › shortcut must remain surfaced when provided",
            captureSrc.contains("GooseTextDoor(\"Scan\""),
        )
    }
}
