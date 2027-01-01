package com.noop.ui.goose

import com.noop.ui.biohack.createDoseEventForSpec
import com.noop.ui.biohack.*
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset

class GoosePkErgonomicsAndPolishTest {

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui"),
            File("app/src/main/java/com/noop/ui"),
            File("android/app/src/main/java/com/noop/ui"),
            File("noop-android/android/app/src/main/java/com/noop/ui"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui directory"
        }
    }

    @Test
    fun calendarDefaultsToScheduledNonDailyCompoundsBuildsSevenDayDepotBarsAndStepUpBadges() {
        val zone = ZoneOffset.UTC
        val nov = YearMonth.of(2026, 11)

        // Daily caffeine all month + weekly Tirzepatide SC stepping up 2.5 -> 5.0 mg on Nov 17
        val doses = buildList {
            for (day in 1..30) {
                add(
                    createDoseEventForSpec(
                        id = "caf_$day",
                        spec = ClinicalCatalog.CAFFEINE,
                        quantity = DoseQuantity(120.0, DoseUnit.MG),
                        takenAtEpochSec = nov.atDay(day).atTime(8, 0).atZone(zone).toEpochSecond(),
                    ),
                )
            }
            // Weekly shots on Nov 3 (2.5), Nov 10 (2.5), Nov 17 (5.0 -> step-up!), Nov 24 (5.0)
            listOf(3 to 2.5, 10 to 2.5, 17 to 5.0, 24 to 5.0).forEach { (d, mg) ->
                add(
                    createDoseEventForSpec(
                        id = "tirz_$d",
                        spec = ClinicalCatalog.TIRZEPATIDE_SC,
                        quantity = DoseQuantity(mg, DoseUnit.MG),
                        takenAtEpochSec = nov.atDay(d).atTime(8, 0).atZone(zone).toEpochSecond(),
                    ),
                )
            }
        }
        val schedule = DoseSchedule(
            id = "sched_tirz",
            compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
            startEpochSec = nov.atDay(3).atTime(8, 0).atZone(zone).toEpochSecond(),
            active = true,
            steps = listOf(
                TitrationStep(0, DoseQuantity(2.5, DoseUnit.MG), 168.0, 14, "2.5 mg weekly"),
                TitrationStep(1, DoseQuantity(5.0, DoseUnit.MG), 168.0, 28, "5.0 mg weekly"),
            ),
            route = Route.SUBCUTANEOUS,
        )

        val model = buildPkCalendarMonthModel(
            yearMonth = nov,
            allDoses = doses,
            activeSchedules = listOf(schedule),
            catalog = ClinicalCatalog.ALL,
            selectedFilterIds = null,
            zone = zone,
        )

        // Default filter selects Tirzepatide and excludes daily Caffeine so grid never turns into dot soup
        assertEquals(setOf(ClinicalCatalog.TIRZEPATIDE_SC.id), model.activeCompoundIds)
        assertFalse(ClinicalCatalog.CAFFEINE.id in model.activeCompoundIds)

        // Step-up badge "2.5→5" appears strictly on Nov 17
        assertEquals("2.5→5", model.stepUpByDate[LocalDate.of(2026, 11, 17)])
        assertEquals(1, model.stepUpByDate.size)

        // Continuous 7-day depot bars span across week rows (Nov 3..9 crosses Sunday/Monday!)
        val totalDepotSpans = model.weeks.sumOf { it.depotSpans.size }
        assertTrue("Expected continuous 7-day depot spans across weeks, got $totalDepotSpans", totalDepotSpans >= 4)
        assertTrue(model.weeks.any { w -> w.depotSpans.any { it.continuesRight } })
        assertTrue(model.weeks.any { w -> w.depotSpans.any { it.continuesLeft } })

        // Toggling ALL (emptySet) reveals daily caffeine dots as well
        val allModel = buildPkCalendarMonthModel(
            yearMonth = nov,
            allDoses = doses,
            activeSchedules = listOf(schedule),
            catalog = ClinicalCatalog.ALL,
            selectedFilterIds = emptySet(),
            zone = zone,
        )
        assertTrue(ClinicalCatalog.CAFFEINE.id in allModel.activeCompoundIds)
    }

    @Test
    fun polishItemsChipDisambiguationShortTabLabelsAndPresetResolutionHold() {
        // Polish #2: Semaglutide SC vs Oral disambiguated cleanly
        val semaSc = formatPkChipLabel(ClinicalCatalog.SEMAGLUTIDE_SC)
        val semaOral = formatPkChipLabel(ClinicalCatalog.SEMAGLUTIDE_ORAL)
        assertEquals("Semaglutide", semaSc)
        assertEquals("Semaglutide oral", semaOral)
        assertNotEquals(semaSc, semaOral)
        assertNotEquals(
            formatPkChipLabel(ClinicalCatalog.MELATONIN_IR),
            formatPkChipLabel(ClinicalCatalog.MELATONIN_ER),
        )

        // Polish #3: Tab labels never exceed 8 chars so none clip mid-word on narrow phones
        for (tab in GoosePkTab.entries) {
            assertTrue(
                "Tab '${tab.label}' too long for 4-tab row without clipping",
                tab.label.length <= 8,
            )
            assertFalse("Tab must not contain clipped '&'", tab.label.contains("&"))
        }
        assertTrue(GoosePkTab.entries.any { it == GoosePkTab.CALENDAR })
    }

    @Test
    fun allNewAndPolishedPkUiSourcesPassTokenCopyAndLayoutGuards() {
        val gooseDir = locateGooseDir()
        val files = listOf(
            "GoosePkCalendarGrid.kt",
            "GoosePkReconstitutionSheet.kt",
            "GoosePkDoseDetailScreen.kt",
            "GoosePkSurfaceContextPanels.kt",
            "GoosePkScreen.kt",
            "GoosePkDoseSheet.kt",
        )
        val forbidden = listOf(
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bColor\s*\(\s*0[xX]"""),
            Regex("""\bColor\.(White|Black|Red|Green|Blue|Yellow|Gray)\b"""),
            Regex("""\bfontSize\s*=\s*[^\n,]*\.sp\b"""),
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""\btake\s+\d+\s*(mg|mcg|µg|g|iu)\b""", RegexOption.IGNORE_CASE),
        )
        for (name in files) {
            val src = movedGooseSource(gooseDir, name)
            for (rx in forbidden) {
                assertFalse("Guard violation in $name matching '${rx.pattern}'", rx.containsMatchIn(src))
            }
            assertFalse("$name must not use runCatching", Regex("""\brunCatching\s*[({]""").containsMatchIn(src))
        }

        // Verify Polish #1, #4, #5 structural presence
        val panelSrc = movedGooseSource(gooseDir, "GoosePkSurfaceContextPanels.kt")
        assertTrue("Polish #4: Sleep & Recovery panels must use GooseCoreNavRow", panelSrc.contains("GooseCoreNavRow("))

        val reconSrc = movedGooseSource(gooseDir, "GoosePkReconstitutionSheet.kt")
        assertTrue("Reconstitution sheet must display arithmetic disclaimer", reconSrc.contains("PkReconstitutionMath.ARITHMETIC_DISCLAIMER"))

        // Real-device UX Fix #1: Cabinet/preset selection populates/stages form (never calls onSaveDose directly) + Options collapsed
        val sheetSrc = movedGooseSource(gooseDir, "GoosePkDoseSheet.kt")
        val doseLoggerSrc = movedGooseSource(gooseDir, "GooseDoseLoggerScreen.kt")
        assertTrue("Options must push a pane on the same capture deck", doseLoggerSrc.contains("push(\"options\")"))
        assertTrue("Amount edits must be applied to the draft", doseLoggerSrc.contains("controller.amountText = it"))
        assertTrue("Primary action must refuse duplicate submission", doseLoggerSrc.contains("if (busy ||"))
        assertFalse("Advanced options must not invoke the retired host", doseLoggerSrc.contains("DoseLoggerScreen("))

        // Real-device UX Fix #2 & #3: Empty 30D-90D state, LIBRARY tab, collapsed Source toggle
        val screenSrc = movedGooseSource(gooseDir, "GoosePkScreen.kt")
        assertEquals("LIBRARY", GoosePkTab.LEDGER_SCHEDULES.label)
        assertTrue("Fix #2: Empty 30D-90D overlay must show clean 1-line prompt", screenSrc.contains("Log a recurring compound to see 30d–90d trends"))
        assertTrue("Fix #3: Library rows must collapse citations behind sourceExpanded toggle", screenSrc.contains("sourceExpanded = !sourceExpanded"))
        assertTrue("Fix #4: Overlay LaunchedEffect must gate on activeTab == GoosePkTab.MG_OVERLAY_30_90", screenSrc.contains("activeTab != GoosePkTab.MG_OVERLAY_30_90"))
    }

    @Test
    fun realDeviceFix2_unloggedZeroPctCreatineAndOverlayNoiseAreSuppressed() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)

        // With 0 logged doses, 30D-90D selectable compounds is strictly empty (no flat 0 ug Tirzepatide!)
        assertTrue(selectLoggedOverlayCompounds(ClinicalCatalog.ALL, emptyList()).isEmpty())

        // With only Caffeine logged, overlay offers ONLY Caffeine (not unlogged Tirzepatide/Creatine/VitD)
        val caffDose = createDoseEventForSpec(
            id = "c1",
            spec = ClinicalCatalog.CAFFEINE,
            quantity = DoseQuantity(95.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        val loggedOnly = selectLoggedOverlayCompounds(ClinicalCatalog.ALL, listOf(caffDose))
        assertEquals(listOf(ClinicalCatalog.CAFFEINE.id), loggedOnly.map { it.id })

        // Unlogged 0% Creatine SaturationTimeline & unlogged Vitamin D3 TissueStore are strictly omitted
        val fakeCurves = mapOf<String, PkCurveResult>(
            ClinicalCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                compoundId = ClinicalCatalog.CREATINE_MONOHYDRATE.id,
                dailySaturationFraction = listOf("2026-12-01" to 0.0),
                currentSaturationPct = 0.0,
                estimatedWashoutDays = 30,
            ),
            ClinicalCatalog.VITAMIN_D3.id to PkCurveResult.NonKinetic(
                compoundId = ClinicalCatalog.VITAMIN_D3.id,
                reason = "Tissue-stored",
                linkedBiomarkerKey = "Vitamin D",
            ),
        )
        val cards = buildPkHonestyCards(
            allCompounds = ClinicalCatalog.ALL,
            curvesByCompoundId = fakeCurves,
            todayDoses = emptyList(),
            loggedCompoundIds = setOf(ClinicalCatalog.CAFFEINE.id),
            zone = zone,
        )
        assertTrue("Unlogged 0% Creatine & unlogged Vitamin D3 must not emit honesty cards: $cards", cards.isEmpty())
    }
}
