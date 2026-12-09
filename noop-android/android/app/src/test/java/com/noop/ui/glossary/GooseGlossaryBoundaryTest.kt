package com.noop.ui.glossary

import com.noop.analytics.ChargeEvidence
import com.noop.analytics.ChargeProvenance
import com.noop.analytics.ChargeTermBaselineProvenance
import com.noop.analytics.ChargeTermProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.prefs.TemperatureUnit
import com.noop.ui.GooseLogic
import com.noop.ui.RecoveryTier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the glossary's terms, source grammar and method rows (END-STATE §2), and gates the migrated UI
 * packages against internal pipeline strings: no string literal under them may carry a banned token.
 */
class GooseGlossaryBoundaryTest {

    // region GooseGlossary

    @Test
    fun primaryTermsAreTheCanonicalWords() {
        assertEquals("Recovery", GooseGlossary.RECOVERY)
        assertEquals("Strain", GooseGlossary.STRAIN)
        assertEquals("Sleep", GooseGlossary.SLEEP)
        assertEquals("Doses", GooseGlossary.DOSES)
        assertEquals("On board", GooseGlossary.ON_BOARD)
        assertEquals("Overnight impact", GooseGlossary.OVERNIGHT_IMPACT)
        assertEquals("Prior 7d line", GooseGlossary.PRIOR_SEVEN_DAY_LINE)
        assertEquals("br/min", GooseGlossary.BREATHS_PER_MIN_UNIT)
    }

    @Test
    fun metricNamesAndShortLabels() {
        val pairs = listOf(
            GooseGlossary.HRV to GooseGlossary.HRV_SHORT,
            GooseGlossary.RESTING_HR to GooseGlossary.RESTING_HR_SHORT,
            GooseGlossary.RESPIRATORY_RATE to GooseGlossary.RESPIRATORY_RATE_SHORT,
            GooseGlossary.SKIN_TEMP to GooseGlossary.SKIN_TEMP_SHORT,
            GooseGlossary.SPO2 to GooseGlossary.SPO2_SHORT,
            GooseGlossary.STEPS to GooseGlossary.STEPS_SHORT,
            GooseGlossary.CALORIES to GooseGlossary.CALORIES_SHORT,
            GooseGlossary.DISTANCE to GooseGlossary.DISTANCE_SHORT,
            GooseGlossary.DAYTIME_STRESS to GooseGlossary.DAYTIME_STRESS_SHORT,
            GooseGlossary.SLEEP_CONSISTENCY to GooseGlossary.SLEEP_CONSISTENCY_SHORT,
            GooseGlossary.SLEEP_DEBT to GooseGlossary.SLEEP_DEBT_SHORT,
            GooseGlossary.SLEEP_NEED to GooseGlossary.SLEEP_NEED_SHORT,
        )
        assertEquals(
            listOf(
                "HRV", "Resting HR", "Respiratory rate", "Skin temp", "SpO₂", "Steps", "Calories", "Distance",
                "Daytime stress", "Sleep consistency", "Sleep debt", "Sleep need",
            ),
            pairs.map { it.first },
        )
        assertEquals(12, pairs.map { it.first }.toSet().size)
        assertEquals(12, pairs.map { it.second }.toSet().size)
        for ((name, short) in pairs) assertTrue("$short is longer than $name", short.length <= name.length)
    }

    @Test
    fun sleepStageAndNightLabels() {
        assertEquals(
            listOf("Awake", "REM", "Light", "Deep"),
            listOf(GooseGlossary.STAGE_AWAKE, GooseGlossary.STAGE_REM, GooseGlossary.STAGE_LIGHT, GooseGlossary.STAGE_DEEP),
        )
        assertEquals("Time asleep", GooseGlossary.SLEEP_ASLEEP)
        assertEquals("In bed", GooseGlossary.SLEEP_IN_BED)
        assertEquals("Efficiency", GooseGlossary.SLEEP_EFFICIENCY)
    }

    @Test
    fun recoveryTierWordBoundaries() {
        assertNull(GooseGlossary.recoveryTierWord(null))
        assertEquals("Low", GooseGlossary.recoveryTierWord(0))
        assertEquals("Low", GooseGlossary.recoveryTierWord(33))
        assertEquals("Moderate", GooseGlossary.recoveryTierWord(34))
        assertEquals("Moderate", GooseGlossary.recoveryTierWord(66))
        assertEquals("Primed", GooseGlossary.recoveryTierWord(67))
        assertEquals("Primed", GooseGlossary.recoveryTierWord(100))
        assertEquals("Low", GooseGlossary.recoveryTierWord(-5))
        assertEquals("Primed", GooseGlossary.recoveryTierWord(140))
    }

    /** Until the legacy screens are migrated, both tier definitions are live: they must not disagree. */
    @Test
    fun recoveryTierWordAgreesWithTheLegacyTier() {
        for (score in 0..100) {
            val expected = when (GooseLogic.recoveryTier(score.toDouble())) {
                RecoveryTier.High -> "Primed"
                RecoveryTier.Medium -> "Moderate"
                RecoveryTier.Low -> "Low"
                RecoveryTier.Calibrating -> null
            }
            assertEquals("score $score", expected, GooseGlossary.recoveryTierWord(score))
        }
    }

    @Test
    fun sleepDebtIsNeverASignedNumber() {
        assertEquals("On target", GooseGlossary.formatSleepDebt(0))
        assertEquals("On target", GooseGlossary.formatSleepDebt(-14))
        assertEquals("On target", GooseGlossary.formatSleepDebt(Int.MIN_VALUE))
        assertEquals("1m debt", GooseGlossary.formatSleepDebt(1))
        assertEquals("45m debt", GooseGlossary.formatSleepDebt(45))
        assertEquals("59m debt", GooseGlossary.formatSleepDebt(59))
        assertEquals("1h debt", GooseGlossary.formatSleepDebt(60))
        assertEquals("1h 1m debt", GooseGlossary.formatSleepDebt(61))
        assertEquals("1h 15m debt", GooseGlossary.formatSleepDebt(75))
        assertEquals("1h 30m debt", GooseGlossary.formatSleepDebt(90))
        assertEquals("2h debt", GooseGlossary.formatSleepDebt(120))
        assertEquals("12h 5m debt", GooseGlossary.formatSleepDebt(725))
        for (minutes in -200..2000) assertFalse(GooseGlossary.formatSleepDebt(minutes).contains(Regex("[-−+]")))
    }

    @Test
    fun sleepSufficiency() {
        assertEquals("94% of 7h 50m need", GooseGlossary.formatSleepSufficiency(444, 470))
        assertEquals("100% of 8h need", GooseGlossary.formatSleepSufficiency(480, 480))
        assertEquals("113% of 8h need", GooseGlossary.formatSleepSufficiency(540, 480))
        assertEquals("0% of 7h 30m need", GooseGlossary.formatSleepSufficiency(0, 450))
        assertEquals("0% of 7h 30m need", GooseGlossary.formatSleepSufficiency(-30, 450))
        assertEquals("67% of 45m need", GooseGlossary.formatSleepSufficiency(30, 45))
        assertEquals("—", GooseGlossary.formatSleepSufficiency(444, 0))
        assertEquals("—", GooseGlossary.formatSleepSufficiency(444, -470))
    }

    @Test
    fun vsSevenDay() {
        assertNull(GooseGlossary.formatVsSevenDay(null))
        assertNull(GooseGlossary.formatVsSevenDay(""))
        assertNull(GooseGlossary.formatVsSevenDay("   "))
        assertEquals("+12 ms vs prior 7d", GooseGlossary.formatVsSevenDay("+12 ms"))
        assertEquals("−2 bpm vs prior 7d", GooseGlossary.formatVsSevenDay(" −2 bpm "))
        assertEquals("+3 pts vs prior 7d", GooseGlossary.formatVsSevenDay("+3 pp"))
        assertEquals("+3pts vs prior 7d", GooseGlossary.formatVsSevenDay("+3pp"))
        assertEquals("+3 pts vs prior 7d", GooseGlossary.formatVsSevenDay("+3 pp vs 7d"))
        assertEquals("+3 pts vs prior 7d", GooseGlossary.formatVsSevenDay("+3 pp vs prior 7d"))
        assertEquals("−6% vs prior 7d", GooseGlossary.formatVsSevenDay("−6% vs prior 7d vs 7d"))
        assertEquals("+3 pts vs prior 7d", GooseGlossary.formatVsSevenDay("+3 pts"))
        assertEquals("approx +1 bpm vs prior 7d", GooseGlossary.formatVsSevenDay("approx +1 bpm"))
    }

    // endregion

    // region GooseSourceLabel

    @Test
    fun primaryStrapIsSilentAndTheOtherFourAreHuman() {
        assertNull(GooseSourceLabel.footerLabel(GooseDataSourceKind.PRIMARY_STRAP))
        assertNull(GooseSourceLabel.inlineSuffix(GooseDataSourceKind.PRIMARY_STRAP))
        assertEquals("Imported", GooseSourceLabel.footerLabel(GooseDataSourceKind.IMPORTED_HISTORY))
        assertEquals("Health Connect", GooseSourceLabel.footerLabel(GooseDataSourceKind.HEALTH_CONNECT))
        assertEquals("Estimated", GooseSourceLabel.footerLabel(GooseDataSourceKind.MODEL_ESTIMATE))
        assertEquals("Edited", GooseSourceLabel.footerLabel(GooseDataSourceKind.USER_EDITED))
        assertEquals("est.", GooseSourceLabel.inlineSuffix(GooseDataSourceKind.MODEL_ESTIMATE))
        assertEquals(
            listOf(GooseDataSourceKind.MODEL_ESTIMATE),
            GooseDataSourceKind.entries.filter { GooseSourceLabel.inlineSuffix(it) != null },
        )
        assertEquals(5, GooseDataSourceKind.entries.size)
    }

    @Test
    fun syncRecency() {
        val now = 1_800_000_000L
        assertEquals("Synced 2m ago · 84%", GooseSourceLabel.formatSyncRecency(now - 120, now, 84))
        assertEquals("Synced just now", GooseSourceLabel.formatSyncRecency(now, now, null))
        assertEquals("Synced just now", GooseSourceLabel.formatSyncRecency(now - 59, now, null))
        assertEquals("Synced 1m ago", GooseSourceLabel.formatSyncRecency(now - 60, now, null))
        assertEquals("Synced 59m ago", GooseSourceLabel.formatSyncRecency(now - 3599, now, null))
        assertEquals("Synced 1h ago", GooseSourceLabel.formatSyncRecency(now - 3600, now, null))
        assertEquals("Synced 23h ago", GooseSourceLabel.formatSyncRecency(now - 86399, now, null))
        assertEquals("Synced 1d ago", GooseSourceLabel.formatSyncRecency(now - 86400, now, null))
        // A clock that reads earlier than the sync is "just now", never a negative age.
        assertEquals("Synced just now", GooseSourceLabel.formatSyncRecency(now + 500, now, null))
        assertEquals("Not synced yet", GooseSourceLabel.formatSyncRecency(null, now, null))
        assertEquals("Not synced yet", GooseSourceLabel.formatSyncRecency(0, now, null))
        assertEquals("Not synced yet · 12%", GooseSourceLabel.formatSyncRecency(null, now, 12))
        assertEquals("Synced 2m ago · 100%", GooseSourceLabel.formatSyncRecency(now - 120, now, 130))
        assertEquals("Synced 2m ago · 0%", GooseSourceLabel.formatSyncRecency(now - 120, now, -1))
    }

    @Test
    fun syncOrImportStatusAndTopBarOfflineBadgeAreHonest() {
        val now = 1_800_000_000L
        assertEquals(
            "Synced 2m ago · 84%",
            GooseSourceLabel.formatSyncOrImportStatus(now - 120, now, isImported = true, fallbackTimeLabel = "Dec 7", batteryPct = 84),
        )
        assertEquals(
            "Imported · Dec 7",
            GooseSourceLabel.formatSyncOrImportStatus(null, now, isImported = true, fallbackTimeLabel = "Dec 7"),
        )
        assertEquals(
            "Imported",
            GooseSourceLabel.formatSyncOrImportStatus(null, now, isImported = true, fallbackTimeLabel = "  "),
        )
        assertEquals(
            "Imported",
            GooseSourceLabel.formatSyncOrImportStatus(null, now, isImported = true, fallbackTimeLabel = null),
        )
        assertEquals(
            "Updated 2:05 PM",
            GooseSourceLabel.formatSyncOrImportStatus(null, now, isImported = false, fallbackTimeLabel = "2:05 PM"),
        )
        assertEquals(
            "Not synced yet · 50%",
            GooseSourceLabel.formatSyncOrImportStatus(null, now, isImported = false, fallbackTimeLabel = null, batteryPct = 50),
        )

        assertEquals(
            "Offline · synced 2m ago",
            GooseSourceLabel.formatTopBarOfflineBadge(now - 120, now, provenanceNote = "Imported"),
        )
        assertEquals(
            "Offline · imported",
            GooseSourceLabel.formatTopBarOfflineBadge(null, now, provenanceNote = "Offline · imported"),
        )
        assertEquals(
            "Offline · not synced",
            GooseSourceLabel.formatTopBarOfflineBadge(null, now, provenanceNote = null),
        )
    }

    @Test
    fun workoutManualNote() {
        val note = "Manual entry · no heart rate"
        assertEquals(note, GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = null))
        assertEquals(note, GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = 0.0))
        assertEquals(note, GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = -1.0))
        assertEquals(note, GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = Double.NaN))
        assertNull(GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = 0.1))
        assertNull(GooseSourceLabel.workoutManualNoHrNote(hasHr = true, strain = null))
        assertNull(GooseSourceLabel.workoutManualNoHrNote(hasHr = true, strain = 0.0))
        assertNull(GooseSourceLabel.workoutManualNoHrNote(hasHr = true, strain = 12.4))
    }

    @Test
    fun daySourceResolver() {
        val strap = GooseDataSourceKind.PRIMARY_STRAP
        val imported = GooseDataSourceKind.IMPORTED_HISTORY
        assertEquals(strap, GooseSourceLabel.fromDaySource(null))
        assertEquals(strap, GooseSourceLabel.fromDaySource(""))
        assertEquals(strap, GooseSourceLabel.fromDaySource("  "))
        assertEquals(strap, GooseSourceLabel.fromDaySource("my-whoop-noop"))
        assertEquals(strap, GooseSourceLabel.fromDaySource(" Strap-2-NOOP "))
        assertEquals(strap, GooseSourceLabel.fromDaySource("goose_mg_live"))
        assertEquals(strap, GooseSourceLabel.fromDaySource("local-cache"))
        // The phone's own step counter is silent like the strap, never a fifth label.
        for (phone in listOf("phone", "Phone", " PHONE ", "pedometer", "device-pedometer", "Android-Sensor")) {
            assertEquals(phone, strap, GooseSourceLabel.fromDaySource(phone))
            assertNull(phone, GooseSourceLabel.footerLabel(GooseSourceLabel.fromDaySource(phone)))
        }
        assertEquals(GooseDataSourceKind.HEALTH_CONNECT, GooseSourceLabel.fromDaySource("health-connect"))
        assertEquals(imported, GooseSourceLabel.fromDaySource("my-whoop"))
        assertEquals(imported, GooseSourceLabel.fromDaySource("whoop_csv_import"))
        assertEquals(imported, GooseSourceLabel.fromDaySource("apple-health"))
        assertEquals(imported, GooseSourceLabel.fromDaySource("activity-file"))
        assertEquals(imported, GooseSourceLabel.fromDaySource("oura-import"))
    }

    @Test
    fun chargeProvenanceResolver() {
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromChargeProvenance(null))
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromChargeProvenance(charge("stored")))
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromChargeProvenance(charge("legacy")))
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromChargeProvenance(charge("none")))
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromChargeProvenance(charge("garbage")))
        assertEquals(GooseDataSourceKind.IMPORTED_HISTORY, GooseSourceLabel.fromChargeProvenance(charge("imported")))
        assertEquals(GooseDataSourceKind.HEALTH_CONNECT, GooseSourceLabel.fromChargeProvenance(charge("external")))
    }

    @Test
    fun pkProvenanceResolver() {
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromPkProvenance(null))
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromPkProvenance(" "))
        // Every modelled curve is an estimate and keeps its inline suffix, a personal half-life included.
        for (tier in PkProvenanceTier.entries) {
            val kind = GooseSourceLabel.fromPkProvenance(tier.name)
            assertEquals(tier.name, GooseDataSourceKind.MODEL_ESTIMATE, kind)
            assertEquals(tier.name, "est.", GooseSourceLabel.inlineSuffix(kind))
        }
        assertEquals(GooseDataSourceKind.MODEL_ESTIMATE, GooseSourceLabel.fromPkProvenance("SOME_FUTURE_TIER"))
    }

    @Test
    fun pkFooterLabel() {
        assertNull(GooseSourceLabel.pkFooterLabel(null))
        assertNull(GooseSourceLabel.pkFooterLabel(""))
        assertNull(GooseSourceLabel.pkFooterLabel("  "))
        val custom = setOf(PkProvenanceTier.USER_OVERRIDE, PkProvenanceTier.USER_CUSTOM)
        for (tier in PkProvenanceTier.entries) {
            val expected = if (tier in custom) "Estimated · custom half-life" else "Estimated"
            assertEquals(tier.name, expected, GooseSourceLabel.pkFooterLabel(tier.name))
        }
        assertEquals("Estimated · custom half-life", GooseSourceLabel.pkFooterLabel(" ${PkProvenanceTier.USER_CUSTOM.name} "))
        assertEquals("Estimated", GooseSourceLabel.pkFooterLabel("SOME_FUTURE_TIER"))
    }

    @Test
    fun sleepSessionResolver() {
        assertEquals(GooseDataSourceKind.PRIMARY_STRAP, GooseSourceLabel.fromSleepSession(isImported = false, isEdited = false))
        assertEquals(GooseDataSourceKind.IMPORTED_HISTORY, GooseSourceLabel.fromSleepSession(isImported = true, isEdited = false))
        assertEquals(GooseDataSourceKind.USER_EDITED, GooseSourceLabel.fromSleepSession(isImported = false, isEdited = true))
        assertEquals(GooseDataSourceKind.USER_EDITED, GooseSourceLabel.fromSleepSession(isImported = true, isEdited = true))
    }

    @Test
    fun sleepFooterLabel() {
        assertNull(GooseSourceLabel.sleepFooterLabel(isImported = false, isEdited = false))
        assertEquals("Imported", GooseSourceLabel.sleepFooterLabel(isImported = true, isEdited = false))
        assertEquals("Edited", GooseSourceLabel.sleepFooterLabel(isImported = false, isEdited = true))
        assertEquals("Imported · Edited", GooseSourceLabel.sleepFooterLabel(isImported = true, isEdited = true))
    }

    /** No resolver or label ever hands a screen one of the strings the grammar retires. */
    @Test
    fun noLabelCarriesJargon() {
        val labels = GooseDataSourceKind.entries.flatMap {
            listOfNotNull(GooseSourceLabel.footerLabel(it), GooseSourceLabel.inlineSuffix(it))
        } + GooseSourceLabel.workoutManualNoHrNote(false, null)!! + GooseSourceLabel.formatSyncRecency(null, 0, 50) +
            GooseSourceLabel.formatSyncOrImportStatus(null, 0, isImported = true, fallbackTimeLabel = "Dec 7") +
            GooseSourceLabel.formatSyncOrImportStatus(null, 0, isImported = true) +
            GooseSourceLabel.formatSyncOrImportStatus(null, 0, isImported = false, fallbackTimeLabel = "2:05 PM") +
            GooseSourceLabel.formatTopBarOfflineBadge(1000L, 1120L) +
            GooseSourceLabel.formatTopBarOfflineBadge(null, 0) +
            PkProvenanceTier.entries.mapNotNull { GooseSourceLabel.pkFooterLabel(it.name) } +
            GooseSourceLabel.sleepFooterLabel(isImported = true, isEdited = true)!!
        for (label in labels) assertEquals(label, emptyList<String>(), bannedTokensIn(label))
    }

    // endregion

    // region GooseMethodWorking

    @Test
    fun journalImpactRows() {
        val working = GooseMethodWorking.journalImpact(
            effect = 7.5, ciLow = 4.0, ciHigh = 11.0, nWith = 14, nWithout = 18, fdrP = 0.0123, lagDays = 1, unit = "ms",
        )
        assertEquals("How this is calculated", working.title)
        assertTrue(working.summary.isNotBlank())
        assertEquals(
            listOf(
                "Average difference" to "+7.5 ms",
                "95% confidence range" to "+4 to +11 ms",
                "Sample size" to "14 days with · 18 days without",
                "Timing" to "Next day",
                "Adjusted p-value" to "0.012 (corrected for multiple comparisons)",
            ),
            working.rows,
        )
    }

    @Test
    fun journalImpactBoundaries() {
        val negative = GooseMethodWorking.journalImpact(-2.04, -5.26, 0.04, 1, 0, 0.00004, 0, "%").rows.toMap()
        assertEquals("−2%", negative["Average difference"])
        assertEquals("−5.3 to 0%", negative["95% confidence range"])
        assertEquals("1 day with · 0 days without", negative["Sample size"])
        assertEquals("Same day", negative["Timing"])
        assertEquals("below 0.001 (corrected for multiple comparisons)", negative["Adjusted p-value"])

        val missing = GooseMethodWorking.journalImpact(Double.NaN, 1.0, null, 12, 15, Double.POSITIVE_INFINITY, 3, "bpm")
        assertEquals(listOf("Sample size", "Timing"), missing.rows.map { it.first })
        assertEquals("3 days later", missing.rows.toMap()["Timing"])

        val halfRange = GooseMethodWorking.journalImpact(1.0, Double.NaN, 2.0, 10, 10, null, -2, "").rows.toMap()
        assertEquals("+1", halfRange["Average difference"])
        assertFalse(halfRange.containsKey("95% confidence range"))
        assertEquals("2 days earlier", halfRange["Timing"])
    }

    @Test
    fun correlationRows() {
        assertEquals(
            listOf("Correlation" to "Moderate positive (0.48)", "Sample size" to "32 days", "Timing" to "Same day"),
            GooseMethodWorking.correlation(r = 0.48, nDays = 32, lagDays = 0).rows,
        )
        fun words(r: Double?) = GooseMethodWorking.correlation(r, 30, 0).rows.first().second
        assertEquals("Negligible (0.00)", words(0.0))
        assertEquals("Negligible (0.00)", words(-0.004))
        assertEquals("Negligible (−0.09)", words(-0.09))
        assertEquals("Weak positive (0.10)", words(0.1))
        assertEquals("Weak negative (−0.29)", words(-0.29))
        assertEquals("Moderate positive (0.30)", words(0.3))
        assertEquals("Strong negative (−0.50)", words(-0.5))
        assertEquals("Strong positive (1.00)", words(1.0))
        assertEquals("—", words(null))
        assertEquals("—", words(Double.NaN))
        assertEquals("1 day", GooseMethodWorking.correlation(0.5, 1, 2).rows[1].second)
        assertEquals("2 days later", GooseMethodWorking.correlation(0.5, 1, 2).rows[2].second)
    }

    @Test
    fun recoveryDriverRows() {
        val hrv = term(id = "hrv", unit = "ms", quality = "measured", mean = 62.4, sigma = 9.1, nights = 28, z = 0.84, weight = 0.5)
        assertEquals(
            listOf(
                "Input" to "Measured",
                "Your baseline" to "62 ± 9 ms · 28 nights",
                "Distance from baseline" to "0.8 standard deviations above",
                "Weight in Recovery" to "50%",
            ),
            GooseMethodWorking.recoveryDriver(hrv, TemperatureUnit.CELSIUS).rows,
        )
        val skin = term(id = "skin", unit = "degC", quality = "estimated_rr", mean = 33.14, sigma = 0.42, nights = 14, z = -1.26, weight = 0.1)
        val skinRows = GooseMethodWorking.recoveryDriver(skin, TemperatureUnit.CELSIUS).rows.toMap()
        assertEquals("Estimated", skinRows["Input"])
        assertEquals("33.1 ± 0.4 °C · 14 nights", skinRows["Your baseline"])
        assertEquals("1.3 standard deviations below", skinRows["Distance from baseline"])
        assertEquals("10%", skinRows["Weight in Recovery"])

        // Fahrenheit: the mean converts in full, the spread only scales, and nothing but temperature moves.
        val skinF = GooseMethodWorking.recoveryDriver(skin, TemperatureUnit.FAHRENHEIT).rows.toMap()
        assertEquals("91.7 ± 0.8 °F · 14 nights", skinF["Your baseline"])
        assertEquals(skinRows - "Your baseline", skinF - "Your baseline")
        assertEquals(
            GooseMethodWorking.recoveryDriver(hrv, TemperatureUnit.CELSIUS),
            GooseMethodWorking.recoveryDriver(hrv, TemperatureUnit.FAHRENHEIT),
        )
    }

    @Test
    fun recoveryDriverBoundaries() {
        val absent = term(id = "resp", unit = "br/min", quality = "absent", mean = null, sigma = null, nights = 0, z = null, weight = null)
        assertEquals(listOf("Input" to "Not available"), GooseMethodWorking.recoveryDriver(absent, TemperatureUnit.CELSIUS).rows)

        val nan = term(id = "rhr", unit = "bpm", quality = "no_baseline", mean = Double.NaN, sigma = 2.0, nights = 9, z = Double.NaN, weight = Double.NaN)
        assertEquals(listOf("Input" to "No baseline yet"), GooseMethodWorking.recoveryDriver(nan, TemperatureUnit.FAHRENHEIT).rows)

        val atBaseline = term(id = "rhr", unit = "bpm", quality = "refused", mean = 52.0, sigma = 3.0, nights = 0, z = -0.04, weight = 0.25)
        assertEquals(
            listOf("Input" to "Not used", "Distance from baseline" to "At your baseline", "Weight in Recovery" to "25%"),
            GooseMethodWorking.recoveryDriver(atBaseline, TemperatureUnit.CELSIUS).rows,
        )
        assertEquals("Estimated", GooseMethodWorking.recoveryDriver(absent.copy(quality = "estimated_stages"), TemperatureUnit.CELSIUS).rows.first().second)
    }

    /** The working states the statistics in words; the retired tags never reach a row. */
    @Test
    fun methodRowsCarryNoRawStatisticsTags() {
        val text = listOf(
            GooseMethodWorking.journalImpact(7.5, 4.0, 11.0, 14, 18, 0.0123, 1, "ms"),
            GooseMethodWorking.journalImpact(
                7.5, 4.0, 11.0, 14, 18, 0.025, 1, "ms",
                isAutocorrelationAdjusted = true, holmMetricCount = 3, minPoweredNights = 14,
            ),
            GooseMethodWorking.correlation(0.48, 32, 0),
            GooseMethodWorking.recoveryDriver(term("hrv", "ms", "measured", 62.4, 9.1, 28, 0.84, 0.5), TemperatureUnit.CELSIUS),
        ).flatMap { w -> listOf(w.title, w.summary) + w.rows.flatMap { listOf(it.first, it.second) } }
        for (line in text) {
            val upper = line.uppercase()
            for (tag in listOf("BY-FDR", "FDR", "PEARSON", "GATE", "SHADOW", "T-104", "H-104", "Σ")) {
                assertFalse("$line carries $tag", upper.contains(tag))
            }
            assertEquals(line, emptyList<String>(), bannedTokensIn(line))
        }
        val adjusted = GooseMethodWorking.journalImpact(
            7.5, 4.0, 11.0, 14, 18, 0.025, 1, "ms",
            isAutocorrelationAdjusted = true, holmMetricCount = 3, minPoweredNights = 14,
        )
        assertTrue(adjusted.summary.contains("Observational association", ignoreCase = true))
        assertTrue(adjusted.summary.contains("autocorrelation", ignoreCase = true))
        assertTrue(adjusted.summary.contains("3 metrics"))
    }

    // endregion

    // region jargon scanner

    @Test
    fun scannerFlagsEveryBannedToken() {
        val snippets = mapOf(
            "WHOOP CSV" to """val a = "WHOOP CSV baseline · Local"""",
            "USER_OVERRIDE" to """Text(text = "PERSONAL HALF-LIFE OVERRIDE (USER_OVERRIDE)")""",
            "POP. EST" to """Text("POP. EST.", style = x)""",
            "SHADOW" to """val label = "SHADOW · 2 CHALLENGERS"""",
            "20S BUCKETS" to """val k = "HR · 20S BUCKETS"""",
            "STAGE 00" to """val s = "STAGE 00 · IDLE"""",
            ".noopbak" to """val name = "backup-${'$'}day.noopbak"""",
            "USDA" to """val src = "Source: USDA FoodData Central"""",
            "BLS" to """val src = "BLS survey average"""",
            "ZXING" to """val scanner = "ZXING"""",
            "TESSERACT" to """val ocr = "TESSERACT 5"""",
            "v1_stored" to """val tag = "recovery-v1_stored"""",
            "NOOP" to """val who = "Computed by NOOP on this phone"""",
            "BY-FDR" to """val tag = "BY-FDR q 0.04"""",
            "PEARSON" to """val tag = "PEARSON r 0.48"""",
            "Bateman" to """val model = "Bateman absorption"""",
            "Body Load" to """val title = "Body Load"""",
            "Dual-Lane" to """val title = "Dual-Lane view"""",
            "NADIR" to """val tag = "NADIR +3.0h"""",
            "EPOCHS" to """val grain = "30S EPOCHS"""",
            "TRIMP" to """val load = "182 TRIMP"""",
            "Tmax" to """val peak = "Tmax 0.75h"""",
            "t½" to """val half = "t½ 5.5h"""",
            "lanes in band" to """val radar = "4/4 lanes in band"""",
            "Charge" to """val state = "Charge unavailable"""",
            "CHARGE" to """val kicker = "CHARGE 63%"""",
            "PK" to """val title = "PK curve"""",
            "Effort" to """val title = "Effort score"""",
            "IN RANGE" to """val tag = "IN RANGE"""",
            "OUTSIDE RANGE" to """val tag = "OUTSIDE RANGE"""",
            "TYPICAL RANGE" to """val band = "BASELINE 3/14 · TYPICAL RANGE"""",
            "LOW CONF" to """val tag = "LOW CONF · HRV"""",
            "PERSONAL RANGE" to """val legend = "PERSONAL RANGE"""",
            "NO STAGE DATA" to """val ctx = "NO STAGE DATA"""",
            "HRV WINDOWS" to """val cause = "HRV WINDOWS 3 / 5"""",
            "HRV OVER-COUNT" to """val cause = "HRV OVER-COUNT"""",
            "RESP ESTIMATED" to """val cause = "RESP ESTIMATED"""",
            "BASELINE STALE" to """val cause = "BASELINE STALE"""",
            "IMPORT-SEEDED" to """val cause = "IMPORT-SEEDED"""",
            "PERSONAL BASELINES" to """val trail = "PERSONAL BASELINES"""",
            "DAYS OUTSIDE" to """val strip = "3 DAYS OUTSIDE"""",
            "NO BASELINE" to """val q = "NO BASELINE"""",
            "SINCE RESET" to """val trail = "SINCE RESET 12 Nov"""",
            "NO DATA" to """val q = "NO DATA"""",
        )
        assertEquals(BANNED_TOKENS.toSet(), snippets.keys)
        for ((token, snippet) in snippets) {
            val found = scanForJargon("Snippet.kt", snippet)
            assertEquals("$token in: $snippet -> $found", 1, found.size)
            assertTrue(found.single(), found.single().startsWith("Snippet.kt:1: ") && found.single().contains(token))
        }
    }

    @Test
    fun scannerMatchesPipelineStringsInAnyCaseAndAcronymsOnlyAsWords() {
        fun found(literal: String) = scanForJargon("Snippet.kt", "val s = \"$literal\"").map { it.substringAfter(": ").substringBefore(" in ") }
        assertEquals(listOf("WHOOP CSV"), found("Whoop csv import"))
        assertEquals(listOf("USER_OVERRIDE"), found("tier: user_override"))
        assertEquals(listOf("POP. EST"), found("Pop. est."))
        assertEquals(listOf("20S BUCKETS"), found("20s buckets"))
        assertEquals(listOf("STAGE 00"), found("Stage 00"))
        assertEquals(listOf(".noopbak"), found("Backup.NOOPBAK"))
        assertEquals(listOf("ZXING"), found("zxing-core"))
        assertEquals(listOf("TESSERACT"), found("Tesseract OCR"))
        assertEquals(listOf("v1_stored"), found("V1_STORED"))
        // The four acronyms are exact-case whole words, so ordinary words that hold the letters pass.
        for (clean in listOf("Shadow", "SHADOWS", "OVERSHADOW", "shadow", "Usda", "USDAX", "bls", "TABLS", "Noop", "noop", "NOOPS")) {
            assertEquals(clean, emptyList<String>(), found(clean))
        }
        assertEquals(listOf("SHADOW", "USDA", "BLS", "NOOP"), found("SHADOW, USDA/BLS (NOOP)"))
        // The retired synonyms: pipeline words in any case, the four polysemous ones only as exact whole words.
        assertEquals(listOf("NADIR"), found("Nadir +3.0h"))
        assertEquals(listOf("EPOCHS"), found("30s epochs"))
        assertEquals(listOf("TRIMP"), found("182 trimp"))
        assertEquals(listOf("Tmax"), found("TMAX 0.75h"))
        assertEquals(listOf("t½"), found("T½ 5.5h"))
        assertEquals(listOf("Body Load"), found("BODY LOAD"))
        assertEquals(listOf("lanes in band"), bannedTokensIn("4/4 Lanes In Band"))
        for (clean in listOf("Recharge", "Charger", "Charged", "charge", "RECHARGE", "PKG", "Pk", "Effortless", "effort", "Efforts")) {
            assertEquals(clean, emptyList<String>(), found(clean))
        }
        assertEquals(listOf("Charge", "CHARGE", "PK", "Effort"), found("Charge, CHARGE (PK) Effort"))
        for (clean in listOf(
            "Low confidence", "Personal range", "No stage data", "HRV windows", "HRV over-count",
            "Resp estimated", "Baseline stale", "Import-seeded", "Personal baselines", "3 days outside",
            "No baseline", "Since reset 12 Nov", "No data",
        )) {
            assertEquals(clean, emptyList<String>(), found(clean))
        }
        assertEquals(
            listOf(
                "LOW CONF", "PERSONAL RANGE", "NO STAGE DATA", "HRV WINDOWS", "HRV OVER-COUNT",
                "RESP ESTIMATED", "BASELINE STALE", "IMPORT-SEEDED", "PERSONAL BASELINES",
                "DAYS OUTSIDE", "NO BASELINE", "SINCE RESET", "NO DATA",
            ),
            found("LOW CONF PERSONAL RANGE NO STAGE DATA HRV WINDOWS HRV OVER-COUNT RESP ESTIMATED BASELINE STALE IMPORT-SEEDED PERSONAL BASELINES 3 DAYS OUTSIDE NO BASELINE SINCE RESET NO DATA"),
        )
    }

    @Test
    fun scannerExemptsOnlyTheLicenceNoticeFiles() {
        val notice = "val notice = \"Based on NOOP. Barcodes by ZXING, text by TESSERACT, food data from USDA.\""
        assertEquals(emptyList<String>(), scanForJargon("device/AboutScreen.kt", notice))
        assertEquals(emptyList<String>(), scanForJargon("device/Attribution.kt", notice))
        assertEquals(emptyList<String>(), scanForJargon("device/GooseAttribution.kt", notice))
        assertEquals(4, scanForJargon("device/SettingsScreen.kt", notice).size)
        assertEquals(4, scanForJargon("device/AboutScreenRows.kt", notice).size)
        assertEquals(4, scanForJargon("device/AttributionRow.kt", notice).size)
    }

    @Test
    fun scannerReadsEveryKindOfLiteralAndReportsTheLine() {
        val source = listOf(
            "package x",
            "val raw = \"\"\"",
            "    first line",
            "    WHOOP CSV in a raw string",
            "\"\"\"",
            "val nested = \"Source: \${if (imported) \"USDA\" else \"\"} today\"",
            "val quote = '\"'",
            "val after = \"SHADOW\"",
        ).joinToString("\n")
        assertEquals(
            listOf("Snippet.kt:2: WHOOP CSV", "Snippet.kt:6: USDA", "Snippet.kt:8: SHADOW"),
            scanForJargon("Snippet.kt", source).map { it.substringBefore(" in ") },
        )
    }

    @Test
    fun scannerPassesHumanLabelsCommentsAndCode() {
        val clean = listOf(
            "package x",
            "// WHOOP CSV baseline is retired; NOOP is the donor app.",
            "/** Replaces the SHADOW strip and the USER_OVERRIDE tag. /* nested TESSERACT */ still a comment: ZXING */",
            "val tier = PkProvenanceTier.USER_OVERRIDE",
            "val SHADOW = 1",
            "val labels = listOf(\"Imported\", \"Health Connect\", \"Estimated\", \"est.\", \"Edited\")",
            "val note = \"Manual entry · no heart rate\"",
            "val sync = \"Synced 2m ago · 84%\"",
            "val id = \"my-whoop-noop\"",
            "val words = \"Shadows, tables and a snoop\"",
            "val merged = \"NOOPBAK and XNOOP are not the standalone word\"",
            "val plural = \"SHADOWS and TABLS\"",
            "val url = \"https://example.org/a//b\" // BLS",
            "val escaped = \"a \\\" quote then code\"; val x = USDA",
        ).joinToString("\n")
        assertEquals(emptyList<String>(), scanForJargon("Clean.kt", clean))
    }

    /** Every human string the glossary package hands a screen, checked against the same list as the screens. */
    @Test
    fun glossaryOutputsCarryNoBannedTokens() {
        val g = GooseGlossary
        val outputs = listOf(
            g.RECOVERY, g.RECOVERY_PRIMED, g.RECOVERY_STEADY, g.RECOVERY_LOW, g.STRAIN, g.SLEEP, g.DOSES, g.ON_BOARD,
            g.OVERNIGHT_IMPACT, g.PRIOR_SEVEN_DAY_LINE, g.BREATHS_PER_MIN_UNIT, g.HRV, g.HRV_SHORT, g.RESTING_HR, g.RESTING_HR_SHORT, g.RESPIRATORY_RATE,
            g.RESPIRATORY_RATE_SHORT, g.SKIN_TEMP, g.SKIN_TEMP_SHORT, g.SPO2, g.SPO2_SHORT, g.STEPS, g.STEPS_SHORT,
            g.CALORIES, g.CALORIES_SHORT, g.DISTANCE, g.DISTANCE_SHORT, g.DAYTIME_STRESS, g.DAYTIME_STRESS_SHORT,
            g.SLEEP_CONSISTENCY, g.SLEEP_CONSISTENCY_SHORT, g.SLEEP_DEBT, g.SLEEP_DEBT_SHORT, g.SLEEP_NEED,
            g.SLEEP_NEED_SHORT, g.STAGE_AWAKE, g.STAGE_REM, g.STAGE_LIGHT, g.STAGE_DEEP, g.SLEEP_ASLEEP, g.SLEEP_IN_BED,
            g.SLEEP_EFFICIENCY, g.formatSleepDebt(0), g.formatSleepDebt(95), g.formatSleepSufficiency(440, 470),
            g.formatVsSevenDay("+3 pp"),
            GooseSourceLabel.formatSyncRecency(null, 1_000L, null), GooseSourceLabel.formatSyncRecency(880L, 1_000L, 84),
            GooseSourceLabel.workoutManualNoHrNote(hasHr = false, strain = null),
            GooseSourceLabel.sleepFooterLabel(isImported = true, isEdited = true),
        ) + GooseDataSourceKind.entries.flatMap { listOf(GooseSourceLabel.footerLabel(it), GooseSourceLabel.inlineSuffix(it)) } +
            PkProvenanceTier.entries.map { GooseSourceLabel.pkFooterLabel(it.name) }
        for (text in outputs.filterNotNull()) assertEquals(text, emptyList<String>(), bannedTokensIn(text))
    }

    /** The gate itself: every migrated UI package + food-PK bridge & demo fixture producers, as they exist today. */
    @Test
    fun migratedUiPackagesCarryNoBannedTokens() {
        val uiRoot = requireNotNull(uiSourceDir()) { "UI source root not found; boundary check must never skip" }
        val androidRoot = generateSequence(uiRoot) { it.parentFile }.first { File(it, "biohack-core").isDirectory }
        val extraGuardedFiles = listOf(
            File(androidRoot, "biohack-core/src/main/kotlin/com/noop/biohack/pk/PkFoodBridge.kt"),
            File(uiRoot.parentFile, "biohack/DemoPkScenarios.kt"),
        )
        extraGuardedFiles.forEach { assertTrue("$it not found; boundary check must never skip", it.isFile) }
        val files = SCANNED_PACKAGES.map { File(uiRoot, it) }.filter { it.isDirectory }
            .flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() } + extraGuardedFiles
        assertTrue("the glossary package itself must be scanned", files.count { it.parentFile?.name == "glossary" } >= 3)
        val violations = files.flatMap { scanForJargon(it.relativeTo(androidRoot).path, it.readText()) }
        assertTrue(
            "Internal pipeline strings in user-facing UI or PK food/demo bridge. Use GooseSourceLabel / GooseGlossary instead:\n" +
                violations.joinToString("\n"),
            violations.isEmpty(),
        )
    }

    /**
     * The files at the root of `com/noop/ui`, `ui/goose`, `analytics`, and `biohack-core` may only lose banned
     * strings: a string moved out of a migrated package into a helper here raises the count and fails.
     */
    @Test
    fun legacyUiAndAnalyticsJargonDoesNotGrow() {
        val uiRoot = requireNotNull(uiSourceDir()) { "UI source root not found; boundary check must never skip" }
        val androidRoot = generateSequence(uiRoot) { it.parentFile }.first { File(it, "biohack-core").isDirectory }
        val legacyRoots = listOf(
            File(uiRoot, "goose"),
            File(uiRoot.parentFile, "analytics"),
        )
        val biohackRoots = listOf(
            File(uiRoot.parentFile, "biohack"),
            File(androidRoot, "biohack-core/src/main/kotlin"),
        )
        (legacyRoots + biohackRoots).forEach { assertTrue("$it not found; the ratchet must never skip", it.isDirectory) }
        val rootFiles = uiRoot.listFiles { f -> f.isFile && f.extension == "kt" }.orEmpty().toList()
        assertTrue("no Kotlin file at the root of $uiRoot; the ratchet must never skip", rootFiles.isNotEmpty())
        val legacyMatches = (rootFiles + legacyRoots.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() })
            .flatMap { scanForJargon(it.relativeTo(androidRoot).path, it.readText()) }
        val biohackMatches = biohackRoots.flatMap { dir -> dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .flatMap { scanForJargon(it.relativeTo(androidRoot).path, it.readText()) }
        assertTrue(
            "Banned strings in ui/*.kt, ui/goose, and analytics grew to ${legacyMatches.size}, over the ceiling of $LEGACY_JARGON_CEILING. " +
                "Use GooseSourceLabel / GooseGlossary instead of adding one.",
            legacyMatches.size <= LEGACY_JARGON_CEILING,
        )
        assertTrue(
            "Banned strings in com/noop/biohack and biohack-core grew to ${biohackMatches.size}, over the ceiling of $BIOHACK_JARGON_CEILING. " +
                "Use GooseSourceLabel / GooseGlossary instead of adding one.",
            biohackMatches.size <= BIOHACK_JARGON_CEILING,
        )
    }

    // endregion

    private fun charge(state: String) = ChargeProvenance(
        day = "2026-12-01", state = state, modelVersion = null, modelOrdinal = null, constantsFingerprint = null,
        scoreRaw = null, preCapRaw = null, displayInt = null, band = null, reason = "scored", reasonCode = 0,
        reasonDetail = null, confidence = "none", confidenceCode = 0, lowCausesMask = 0, lowCauses = emptyList(),
        flagsMask = 0, flags = emptyList(), compositeZ = null, anchorDay = null, hrvEpochDay = null,
        recoveryEpochDay = null, evidence = ChargeEvidence.EMPTY, terms = emptyList(), challengers = null,
    )

    private fun term(
        id: String,
        unit: String,
        quality: String,
        mean: Double?,
        sigma: Double?,
        nights: Int,
        z: Double?,
        weight: Double?,
    ) = ChargeTermProvenance(
        id = id, unit = unit, quality = quality, qualityCode = 0, value = null,
        baseline = if (mean == null || sigma == null) null else ChargeTermBaselineProvenance(
            meanFold = mean, meanDisplay = mean, spread = sigma, sigmaFold = sigma, sigmaDisplayPlus = sigma,
            domain = "linear", nightsUsed = nights, ageDays = 0, status = "trusted",
        ),
        rawZ = z, saturatedZ = z, nominalWeight = weight ?: 0.0, effectiveWeight = weight, sensitivity = null,
    )

    private companion object {
        val SCANNED_PACKAGES = listOf(
            "glossary", "designsystem", "today", "sleep", "recovery", "strain", "trends", "biohack", "nutrition", "device",
            "healthspan", "goals",
        )

        /** Banned strings left in the root files of `ui`, in `ui/goose` and in `analytics`, measured on train/r2. It only goes down. */
        const val LEGACY_JARGON_CEILING = 325
        /** Banned strings left in internal `com/noop/biohack` and `biohack-core` citations/validators. It only goes down. */
        const val BIOHACK_JARGON_CEILING = 73

        /** Pipeline strings and retired synonyms (END-STATE §2.1): banned in any letter case. */
        private val ANY_CASE_TOKENS = listOf(
            "WHOOP CSV", "USER_OVERRIDE", "POP. EST", "20S BUCKETS", "STAGE 00", ".noopbak", "ZXING", "TESSERACT", "v1_stored",
            "BY-FDR", "PEARSON", "Bateman", "Body Load", "Dual-Lane", "NADIR", "EPOCHS", "TRIMP", "Tmax", "t½", "lanes in band",
        )

        /**
         * Acronyms and words with an ordinary meaning: banned in this exact case as a whole word, so "Shadows",
         * "Recharge", "Effortless" and the id "my-whoop-noop" pass.
         */
        private val WHOLE_WORD_TOKENS =
            listOf(
                "SHADOW", "USDA", "BLS", "NOOP", "Charge", "CHARGE", "PK", "Effort",
                "IN RANGE", "OUTSIDE RANGE", "TYPICAL RANGE",
                "LOW CONF", "PERSONAL RANGE", "NO STAGE DATA", "HRV WINDOWS", "HRV OVER-COUNT",
                "RESP ESTIMATED", "BASELINE STALE", "IMPORT-SEEDED", "PERSONAL BASELINES",
                "DAYS OUTSIDE", "NO BASELINE", "SINCE RESET", "NO DATA",
            ).associateWith { Regex("\\b$it\\b") }

        val BANNED_TOKENS = ANY_CASE_TOKENS + WHOLE_WORD_TOKENS.keys

        /** Files whose licence notices must name the donor app and its libraries verbatim. */
        private val NOTICE_FILE_SUFFIXES = listOf("AboutScreen.kt", "Attribution.kt")

        fun bannedTokensIn(text: String): List<String> =
            ANY_CASE_TOKENS.filter { text.contains(it, ignoreCase = true) } +
                WHOLE_WORD_TOKENS.filterValues { it.containsMatchIn(text) }.keys

        /** One "file:line: token in "literal"" entry per banned token per string literal of [source]. */
        fun scanForJargon(fileName: String, source: String): List<String> =
            if (NOTICE_FILE_SUFFIXES.any { fileName.endsWith(it) }) {
                emptyList()
            } else {
                stringLiterals(source).flatMap { (line, literal) ->
                    bannedTokensIn(literal).map { "$fileName:$line: $it in \"${literal.trim().take(80)}\"" }
                }
            }

        /**
         * The body and 1-based starting line of every string literal in Kotlin [source]. Comments (nested blocks
         * included) and char literals are skipped; a literal runs to its own closing quote, so strings nested in
         * a `${}` template are part of the literal that holds them.
         */
        fun stringLiterals(source: String): List<Pair<Int, String>> {
            val out = mutableListOf<Pair<Int, String>>()
            val n = source.length
            var i = 0
            var line = 1
            while (i < n) {
                val c = source[i]
                when {
                    source.startsWith("//", i) -> while (i < n && source[i] != '\n') i++
                    source.startsWith("/*", i) -> {
                        var depth = 0
                        do {
                            when {
                                source.startsWith("/*", i) -> { depth++; i += 2 }
                                source.startsWith("*/", i) -> { depth--; i += 2 }
                                else -> { if (source[i] == '\n') line++; i++ }
                            }
                        } while (depth > 0 && i < n)
                    }
                    source.startsWith("\"\"\"", i) -> {
                        val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) n else it }
                        val body = source.substring(i + 3, end)
                        out += line to body
                        line += body.count { it == '\n' }
                        i = end + 3
                    }
                    c == '"' -> {
                        val start = ++i
                        val startLine = line
                        var templateDepth = 0
                        var inNested = false
                        while (i < n) {
                            val ch = source[i]
                            if (ch == '\\') { i += 2; continue }
                            if (ch == '"') {
                                if (templateDepth == 0) break
                                inNested = !inNested
                            } else if (!inNested && ch == '{' && (templateDepth > 0 || source[i - 1] == '$')) {
                                templateDepth++
                            } else if (!inNested && ch == '}' && templateDepth > 0) {
                                templateDepth--
                            }
                            if (ch == '\n') line++
                            i++
                        }
                        out += startLine to source.substring(start, minOf(i, n))
                        i++
                    }
                    c == '\'' -> {
                        val close = source.indexOf('\'', i + if (source.getOrNull(i + 1) == '\\') 3 else 2)
                        i = if (close < 0) n else close + 1
                    }
                    else -> { if (c == '\n') line++; i++ }
                }
            }
            return out
        }

        /** The UI source root, tolerant of the test host's working dir (module dir under Gradle, repo root in an IDE). */
        fun uiSourceDir(): File? {
            val userDir = File(System.getProperty("user.dir") ?: ".")
            return listOf(
                "src/main/java/com/noop/ui",
                "app/src/main/java/com/noop/ui",
                "android/app/src/main/java/com/noop/ui",
                "noop-android/android/app/src/main/java/com/noop/ui",
            ).map { File(userDir, it) }.firstOrNull { it.isDirectory }
        }
    }
}
