package com.noop.ui.goose

import com.noop.biohack.DoseEvent
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCurveResult
import com.noop.biohack.pk.PkPresetMode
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
    fun calendarDefaultsToScheduledNonDailyCompoundsBuildsSevenDayDepotBarsAndStepUpBadges() {
        val zone = ZoneOffset.UTC
        val nov = YearMonth.of(2026, 11)

        // Daily caffeine all month + weekly Tirzepatide SC stepping up 2.5 -> 5.0 mg on Nov 17
        val doses = buildList {
            for (day in 1..30) {
                add(
                    createDoseEventForSpec(
                        id = "caf_$day",
                        spec = PkCompoundCatalog.CAFFEINE,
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
                        spec = PkCompoundCatalog.TIRZEPATIDE_SC,
                        quantity = DoseQuantity(mg, DoseUnit.MG),
                        takenAtEpochSec = nov.atDay(d).atTime(8, 0).atZone(zone).toEpochSecond(),
                    ),
                )
            }
        }
        val schedule = DoseSchedule(
            id = "sched_tirz",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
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
            catalog = PkCompoundCatalog.ALL,
            selectedCompoundIds = null,
            zone = zone,
        )

        // Default filter selects Tirzepatide and excludes daily Caffeine so grid never turns into dot soup
        assertEquals(setOf(PkCompoundCatalog.TIRZEPATIDE_SC.id), model.activeCompoundIds)
        assertFalse(PkCompoundCatalog.CAFFEINE.id in model.activeCompoundIds)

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
            catalog = PkCompoundCatalog.ALL,
            selectedCompoundIds = emptySet(),
            zone = zone,
        )
        assertTrue(PkCompoundCatalog.CAFFEINE.id in allModel.activeCompoundIds)
    }

    @Test
    fun polishItemsChipDisambiguationShortTabLabelsBorgStrainAndPresetResolutionHold() {
        // Polish #2: Semaglutide SC vs Oral disambiguated cleanly
        val semaSc = formatPkChipLabel(PkCompoundCatalog.SEMAGLUTIDE_SC)
        val semaOral = formatPkChipLabel(PkCompoundCatalog.SEMAGLUTIDE_ORAL)
        assertEquals("Sema SC", semaSc)
        assertEquals("Sema Oral", semaOral)
        assertNotEquals(semaSc, semaOral)
        assertNotEquals(
            formatPkChipLabel(PkCompoundCatalog.MELATONIN_IR),
            formatPkChipLabel(PkCompoundCatalog.MELATONIN_ER),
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

        // Polish #6: Borg 0–21 strain formatting matches Today / Workout Detail (35.7 effort -> STR 7.5/21)
        assertEquals("STR 7.5/21", formatPkWorkoutBorgStrain(35.7))
        assertEquals("STR 13.4/21", formatPkWorkoutBorgStrain(63.8))
        assertEquals("Session", formatPkWorkoutBorgStrain(null))

        // Preset quantity resolution for Vial, Capsule, and Click-Pen presets
        val vialPreset = PkPreset(
            id = "p_vial",
            compoundId = PkCompoundCatalog.TIRZEPATIDE_SC.id,
            label = "Tirz 2.5mg · 50u",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 10.0,
            diluentMl = 2.0,
            defaultCountOrDose = 2.5,
            unit = DoseUnit.MG,
        )
        assertEquals(DoseQuantity(2.5, DoseUnit.MG), resolvePresetDoseQuantity(vialPreset))

        val capPreset = PkPreset(
            id = "p_cap",
            compoundId = PkCompoundCatalog.L_THEANINE.id,
            label = "200mg × 2",
            mode = PkPresetMode.CAPSULE_TABLET,
            unitStrengthMg = 200.0,
            defaultCountOrDose = 2.0,
            unit = DoseUnit.MG,
        )
        assertEquals(DoseQuantity(400.0, DoseUnit.MG), resolvePresetDoseQuantity(capPreset))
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
            val file = File(gooseDir, name)
            assertTrue("Expected $name to exist", file.isFile)
            val src = file.readText(Charsets.UTF_8)
            for (rx in forbidden) {
                assertFalse("Guard violation in $name matching '${rx.pattern}'", rx.containsMatchIn(src))
            }
            assertFalse("$name must not use runCatching", src.contains("runCatching"))
        }

        // Verify Polish #1, #4, #5, #6 structural presence
        val detailSrc = File(gooseDir, "GoosePkDoseDetailScreen.kt").readText(Charsets.UTF_8)
        assertTrue("Polish #1: WINDOW HR · STRESS must use spaced Row", detailSrc.contains("Arrangement.spacedBy(12.dp)"))
        assertTrue("Polish #5: THIS DAY table row must pad right edge", detailSrc.contains("end = 8.dp"))
        assertTrue(File(gooseDir, "GoosePkVerticalWaterfallMath.kt").readText().contains("PK_PLUME_LEGEND_POPULATION"))
        assertTrue("Polish #6: Workout row must use Borg 0–21 helper", detailSrc.contains("formatPkWorkoutBorgStrain("))

        val panelSrc = File(gooseDir, "GoosePkSurfaceContextPanels.kt").readText(Charsets.UTF_8)
        assertTrue("Polish #4: Sleep & Recovery panels must use 2-line PkActiveLoadContextRow", panelSrc.contains("fun PkActiveLoadContextRow("))

        val reconSrc = File(gooseDir, "GoosePkReconstitutionSheet.kt").readText(Charsets.UTF_8)
        assertTrue("Reconstitution sheet must display arithmetic disclaimer", reconSrc.contains("PkReconstitutionMath.ARITHMETIC_DISCLAIMER"))

        // Real-device UX Fix #1: Cabinet/preset selection populates/stages form (never calls onSaveDose directly) + Options collapsed
        val sheetSrc = File(gooseDir, "GoosePkDoseSheet.kt").readText(Charsets.UTF_8)
        val doseLoggerSrc = File(gooseDir, "GooseDoseLoggerScreen.kt").readText(Charsets.UTF_8)
        val cabinetSectionBlock = doseLoggerSrc
            .substringAfter("private fun DoseCompoundSearchAndCabinetSection", "")
            .substringBefore("private fun GooseDoseStepperCard", "")
        assertTrue("Expected DoseCompoundSearchAndCabinetSection in GooseDoseLoggerScreen.kt", cabinetSectionBlock.isNotEmpty())
        assertFalse("Fix #1: Cabinet/preset chips must never call onSaveDose directly", cabinetSectionBlock.contains("onSaveDose"))
        assertTrue("Fix #1: Secondary sheet fields must collapse behind PkDoseOptionsAccordion", sheetSrc.contains("PkDoseOptionsAccordion(") && doseLoggerSrc.contains("PkDoseOptionsAccordion("))
        assertTrue("Fix #1: Primary CTA must guard against duplicate double-tap submission", sheetSrc.contains("if (submitted) return@GoosePrimaryButton") && doseLoggerSrc.contains("!controller.submitting"))

        // Real-device UX Fix #2 & #3: Empty 30D-90D state, LIBRARY tab, collapsed Source toggle
        val screenSrc = File(gooseDir, "GoosePkScreen.kt").readText(Charsets.UTF_8)
        assertEquals("LIBRARY", GoosePkTab.LEDGER_SCHEDULES.label)
        assertTrue("Fix #2: Empty 30D-90D overlay must show clean 1-line prompt", screenSrc.contains("Log a recurring compound to see 30d–90d trends"))
        assertTrue("Fix #3: Library cards must collapse citations behind SOURCE toggle", screenSrc.contains("SOURCE ▸"))
        assertTrue("Fix #4: Overlay LaunchedEffect must gate on activeTab == GoosePkTab.MG_OVERLAY_30_90", screenSrc.contains("activeTab != GoosePkTab.MG_OVERLAY_30_90"))
    }

    @Test
    fun realDeviceFix2_unloggedZeroPctCreatineAndOverlayNoiseAreSuppressed() {
        val zone = ZoneOffset.UTC
        val day = LocalDate.of(2026, 12, 1)

        // With 0 logged doses, 30D-90D selectable compounds is strictly empty (no flat 0 ug Tirzepatide!)
        assertTrue(selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, emptyList()).isEmpty())

        // With only Caffeine logged, overlay offers ONLY Caffeine (not unlogged Tirzepatide/Creatine/VitD)
        val caffDose = createDoseEventForSpec(
            id = "c1",
            spec = PkCompoundCatalog.CAFFEINE,
            quantity = DoseQuantity(95.0, DoseUnit.MG),
            takenAtEpochSec = day.atTime(8, 0).atZone(zone).toEpochSecond(),
        )
        val loggedOnly = selectLoggedOverlayCompounds(PkCompoundCatalog.ALL, listOf(caffDose))
        assertEquals(listOf(PkCompoundCatalog.CAFFEINE.id), loggedOnly.map { it.id })

        // Unlogged 0% Creatine SaturationTimeline & unlogged Vitamin D3 TissueStore are strictly omitted
        val fakeCurves = mapOf<String, PkCurveResult>(
            PkCompoundCatalog.CREATINE_MONOHYDRATE.id to PkCurveResult.SaturationTimeline(
                compoundId = PkCompoundCatalog.CREATINE_MONOHYDRATE.id,
                dailySaturationFraction = listOf("2026-12-01" to 0.0),
                currentSaturationPct = 0.0,
                estimatedWashoutDays = 30,
            ),
            PkCompoundCatalog.VITAMIN_D3.id to PkCurveResult.NonKinetic(
                compoundId = PkCompoundCatalog.VITAMIN_D3.id,
                reason = "Tissue-stored",
                linkedBiomarkerKey = "Vitamin D",
            ),
        )
        val cards = buildPkHonestyCards(
            allCompounds = PkCompoundCatalog.ALL,
            curvesByCompoundId = fakeCurves,
            todayDoses = emptyList(),
            loggedCompoundIds = setOf(PkCompoundCatalog.CAFFEINE.id),
            zone = zone,
        )
        assertTrue("Unlogged 0% Creatine & unlogged Vitamin D3 must not emit honesty cards: $cards", cards.isEmpty())
    }
}
