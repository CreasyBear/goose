package com.noop.ui

import android.content.res.Configuration
import com.noop.R
import com.noop.TestBleApplication
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import com.noop.ui.recovery.GooseSpo2Data
import com.noop.ui.trends.HealthMonitorVitalDisplayModel
import com.noop.ui.trends.resolveHealthMonitorVitalDisplay
import com.noop.vitals.Spo2HonestyGuard
import java.time.LocalDate
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Behavioral verification of the Blood O₂ Health Monitor readout across empty, raw-counts-only,
 * and calibrated imported states, plus localized runtime resource availability across supported locales.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestBleApplication::class)
class Spo2MissingCaptionTest {

    private val anchor = LocalDate.of(2026, 12, 16)

    @Test
    fun rawCountsPresentGetsTheImportWording() {
        assertEquals(
            R.string.l10n_health_screen_raw_counts_only_needs_an_import_d0e33552,
            spo2MissingCaptionRes(hasRawSpo2 = true),
        )
    }

    @Test
    fun nothingDecodedKeepsTheOriginalWording() {
        assertEquals(
            R.string.l10n_health_screen_no_spo_import_or_health_value_408f8c55,
            spo2MissingCaptionRes(hasRawSpo2 = false),
        )
    }

    /** The whole point is that the two states read differently. */
    @Test
    fun theTwoEmptyStatesAreNotTheSameString() {
        assertNotEquals(spo2MissingCaptionRes(true), spo2MissingCaptionRes(false))
    }

    private data class Spo2Evaluation(
        val model: HealthMonitorUiModel,
        val vital: Vital,
        val display: HealthMonitorVitalDisplayModel,
    )

    private fun evaluateSpo2Display(importedSpo2Pct: Double?, hasRawSpo2: Boolean): Spo2Evaluation {
        val days = (0 until 14).map { back ->
            DailyMetric(
                deviceId = "my-whoop",
                day = anchor.minusDays(back.toLong()).toString(),
                restingHr = 53,
                avgHrv = 61.0,
                respRateBpm = 14.4,
                spo2Pct = if (back == 0) importedSpo2Pct else null,
                spo2Red = if (back == 0 && hasRawSpo2) 18_400 else null,
                spo2Ir = if (back == 0 && hasRawSpo2) 21_200 else null,
                totalSleepMin = 430.0,
            )
        }
        val dayVitals = vitalsFor(
            d = days.first(),
            days = days,
            tempUnit = TemperatureUnit.CELSIUS,
        )
        val latest = latestVitals(
            days = days,
            tempUnit = TemperatureUnit.CELSIUS,
            asOfDay = anchor.toString(),
        )
        if (importedSpo2Pct == null) {
            assertNull(latest.first { it.key == "spo2" }.value)
        } else {
            assertEquals(importedSpo2Pct, latest.first { it.key == "spo2" }.value!!, 1e-6)
        }
        val vitals = dayVitals.filter { it.key != "spo2raw" }
        val model = HealthMonitorReducer.evaluate(
            selectedDate = anchor,
            days = days,
            vitals = vitals,
            spo2ToggleEnabled = true,
            hasRawSpo2Records = hasRawSpo2,
            temp = TemperatureUnit.CELSIUS,
        )
        val spo2Vital = model.vitals.first { it.key == "spo2" }
        val display = resolveHealthMonitorVitalDisplay(
            vital = spo2Vital,
            captionOverride = null,
            spo2State = model.spo2HonestyState.state,
        )
        return Spo2Evaluation(model = model, vital = spo2Vital, display = display)
    }

    @Test
    fun bothCaptionsMatchTheSwiftCatalogueWordForWord() {
        val emptyCaption = "No SpO₂ import or Health value"
        val rawOnlyCaption = "Raw counts only — needs an import"

        // 1. Positive (empty day): no imported SpO2 and no raw counts -> withholds numeric reading and renders empty caption.
        val emptyEval = evaluateSpo2Display(importedSpo2Pct = null, hasRawSpo2 = false)
        assertEquals("—", emptyEval.display.valueText)
        assertEquals(emptyCaption, emptyEval.vital.missingCaption)
        assertEquals(emptyCaption, emptyEval.display.captionLine)
        assertEquals(Spo2HonestyGuard.Spo2NightState.ABSENT, emptyEval.model.spo2HonestyState.state)
        assertEquals(
            GooseSpo2Data.ResolvedDaySpo2.Absent,
            GooseSpo2Data.resolveDaySpo2(dayIso = anchor.toString(), dailyRow = null, hcSpo2ByDay = emptyMap()),
        )

        // 2. Positive (raw-counts-only day): raw counts exist without calibrated import -> withholds numeric reading and renders raw caption.
        val rawOnlyEval = evaluateSpo2Display(importedSpo2Pct = null, hasRawSpo2 = true)
        assertEquals("—", rawOnlyEval.display.valueText)
        assertEquals(rawOnlyCaption, rawOnlyEval.vital.missingCaption)
        assertEquals(rawOnlyCaption, rawOnlyEval.display.captionLine)
        assertEquals(Spo2HonestyGuard.Spo2NightState.ZERO_VALID, rawOnlyEval.model.spo2HonestyState.state)
        assertEquals(
            GooseSpo2Data.ResolvedDaySpo2.Absent,
            GooseSpo2Data.resolveDaySpo2(
                dayIso = anchor.toString(),
                dailyRow = DailyMetric(deviceId = "my-whoop", day = anchor.toString(), spo2Red = 18_400, spo2Ir = 21_200),
                hcSpo2ByDay = emptyMap(),
            ),
        )

        // 3. Negative control: supply a valid imported 97.0% sample on the same day -> shows numeric reading and provenance without either missing caption.
        val importedEval = evaluateSpo2Display(importedSpo2Pct = 97.0, hasRawSpo2 = true)
        val importedValue = importedEval.display.valueText
        assertTrue("Valid imported 97% sample must render numeric reading, got $importedValue", importedValue.contains("97"))
        assertEquals(Spo2HonestyGuard.Spo2NightState.IMPORTED_CSV_ONLY, importedEval.model.spo2HonestyState.state)
        assertFalse(importedValue.contains(emptyCaption) || importedValue.contains(rawOnlyCaption))
        assertFalse(importedEval.display.captionLine.contains(emptyCaption) || importedEval.display.captionLine.contains(rawOnlyCaption))
        assertFalse(importedEval.model.spo2Caption.contains(emptyCaption) || importedEval.model.spo2Caption.contains(rawOnlyCaption))

        val resolved = GooseSpo2Data.resolveDaySpo2(
            dayIso = anchor.toString(),
            dailyRow = DailyMetric(deviceId = "my-whoop", day = anchor.toString(), spo2Pct = 97.0),
            hcSpo2ByDay = emptyMap(),
        )
        assertEquals(GooseSpo2Data.ResolvedDaySpo2.WhoopCsv(spo2Pct = 97.0, ageDays = 0), resolved)
        assertEquals("IMPORTED", resolved.sleepFactorCaption)
    }

    @Test
    fun theNewCaptionIsTranslatedInEveryLocaleTheSiblingIs() {
        val base = RuntimeEnvironment.getApplication()
        val enConfig = Configuration(base.resources.configuration).apply { setLocale(Locale.ENGLISH) }
        val enRes = base.createConfigurationContext(enConfig).resources
        val enEmpty = enRes.getString(R.string.l10n_health_screen_no_spo_import_or_health_value_408f8c55)
        val enRawOnly = enRes.getString(R.string.l10n_health_screen_raw_counts_only_needs_an_import_d0e33552)
        assertNotEquals(enEmpty, enRawOnly)

        val translatedLocales = listOf(
            Locale.GERMAN,
            Locale("es"),
            Locale.FRENCH,
            Locale.ITALIAN,
            Locale("pl"),
            Locale("pt", "PT"),
            Locale("ru"),
            Locale.SIMPLIFIED_CHINESE,
        )
        for (locale in translatedLocales) {
            val config = Configuration(base.resources.configuration).apply { setLocale(locale) }
            val localizedRes = base.createConfigurationContext(config).resources
            val emptyText = localizedRes.getString(R.string.l10n_health_screen_no_spo_import_or_health_value_408f8c55)
            val rawOnlyText = localizedRes.getString(R.string.l10n_health_screen_raw_counts_only_needs_an_import_d0e33552)
            assertTrue("Missing empty SpO2 caption in $locale", emptyText.isNotBlank())
            assertTrue("Missing raw-only SpO2 caption in $locale", rawOnlyText.isNotBlank())
            assertNotEquals("Empty and raw-only captions must remain distinct in $locale", emptyText, rawOnlyText)
            assertNotEquals("Raw-only SpO2 caption fell back to English in $locale", enRawOnly, rawOnlyText)
        }
    }
}
