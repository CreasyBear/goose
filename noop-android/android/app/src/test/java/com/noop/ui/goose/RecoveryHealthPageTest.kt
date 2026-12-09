package com.noop.ui.goose


import com.noop.ui.GooseLogic
import com.noop.ui.HealthMonitorReducer
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.trends.GooseMetricSeriesLoader
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.unit.dp
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.ui.trends.HealthMonitorContent
import com.noop.ui.trends.LiveCardiacMonitorContent
import com.noop.ui.trends.buildHealthMonitorBulletMap
import kotlinx.coroutines.runBlocking
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.core.CoreRead
import com.noop.data.DailyMetric
import com.noop.prefs.TemperatureUnit
import com.noop.ui.latestVitals
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = com.noop.TestBleApplication::class, qualifiers = "w412dp-h915dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class RecoveryHealthPageTest {
    init { Snapshot.sendApplyNotifications() }

    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val anchor = LocalDate.of(2026, 12, 3)
    private val zone = ZoneId.of("Australia/Perth")
    private val charges = listOf(68, 72, 70, 77, 81, 74, 55, 46, 59, 67, 73, 78, 69, 71, 65,
        53, 49, 63, 75, 80, 76, 71, 68, 73, 64, 58, 62, 69, 74, 78)
    private val days = charges.mapIndexed { i, charge ->
        DailyMetric(deviceId = "synthetic-noop", day = anchor.minusDays((charges.lastIndex - i).toLong()).toString(),
            avgHrv = 33 + charge * 0.42 + listOf(-2, 2, 0, 1, 3, -1, 0)[i % 7],
            restingHr = (69 - charge * 0.21).roundToInt(),
            respRateBpm = 15.0 + listOf(-0.1, 0.2, -0.2, 0.1, 0.0)[i % 5],
            skinTempDevC = (68 - charge) * 0.009)
    }

    private val intake = PkDisplayFixture().also { f ->
        listOf(26, 18, 11, 4, 1).forEachIndexed { i, offset ->
            val epoch = anchor.minusDays(offset.toLong()).atTime(19, 0).atZone(zone).toEpochSecond()
            f.dose(PkCompoundCatalog.TIRZEPATIDE_SC, epoch, if (i < 2) 2.5 else if (i < 4) 5.0 else 7.5, "synthetic-dose-$i")
        }
    }

    private fun payload(range: GooseChartRange, logged: Boolean): RecoveryTrendsPayload {
        val history = days.mapIndexed { i, d -> LocalDate.parse(d.day) to charges[i].toDouble() }
        val points = history.map { (day, value) -> CoreRead.Point(day.toString(), value) }
        val hrv = days.map { CoreRead.Point(it.day, it.avgHrv!!) }
        val series = GooseMetricSeriesLoader.buildChartSeries(
            metric = GooseMetricKey.Charge, range = range, anchorDate = anchor, zone = zone, revision = 1,
            rawPoints = points, rawHistory = history, secondaryRawPoints = hrv, sourceIdentity = "recovery",
        )
        val dates = List(range.days.toInt()) { i -> anchor.minusDays(range.days - 1L - i) }
        val byDay = days.associateBy { LocalDate.parse(it.day) }
        val marks = if (logged) {
            val markers = runBlocking { intake.loader.loadMultiWeekStepMarkers(windowDays = range.days.toInt(), endDay = anchor, zone = zone) }
            mapPkStepMarkersToChartMarkers(markers.markers, series.points)
        } else emptyList()
        return RecoveryTrendsPayload(series.datasetKey, range, series.copy(markers = marks), dates, emptyMap(),
            dates.map { byDay[it]?.avgHrv }, dates.map { byDay[it]?.restingHr?.toDouble() },
            dates.map { day -> byDay[day]?.let { 87.0 + (it.avgHrv!! - 59.0) * 0.4 } },
            dates.map { byDay[it]?.skinTempDevC })
    }

    @Composable
    private fun Radar() {
        val radar = remember { GooseDeviationRadarMath.evaluate(anchor, days, temp = TemperatureUnit.CELSIUS) }
        VitalsInRange(radar,
            onToggleRestMode = {}, onToggleSickTag = {}, onOpenMetric = {})
    }

    @Suppress("RememberReturnType")
    @Test fun recoveryRangesAndDriverDetailUseTheRealHistoryChart() {
        var range by mutableStateOf(GooseChartRange.D30)
        var logged by mutableStateOf(true)
        var destination: Triple<GooseMetricKey, GooseChartRange, LocalDate>? = null
        val row = days.last()
        val day = CoreRead.Day(day = anchor.toString(), charge = 78.0, effort = null, rest = 90.0,
            sleepMinutes = 451.0, deepMinutes = 95.0, remMinutes = 102.0, lightMinutes = 254.0,
            efficiency = 0.92, restingHr = row.restingHr, hrv = row.avgHrv, respRate = row.respRateBpm,
            spo2 = null, skinTempDev = row.skinTempDevC, steps = null, chargeConfidence = "solid", chargeBaselineNights = 29)
        val prior = days.dropLast(1).takeLast(7)
        val detail = RecoveryDetailData(day, mapOf(CoreRead.Metric.Hrv to prior.mapNotNull { it.avgHrv }.average(),
            CoreRead.Metric.RestingHr to prior.mapNotNull { it.restingHr }.average()), null, null, emptyMap())
        val nightStart = anchor.minusDays(1).atTime(23, 0).atZone(zone).toEpochSecond()
        val night = runBlocking { intake.loader.loadPreSleepContext(nightStart, nightStart + 8 * 3600, anchor, zone) }
        val strapOnly = runBlocking { PkDisplayFixture().loader.loadPreSleepContext(nightStart, nightStart + 8 * 3600, anchor, zone) }
        compose.setContent {
            GooseTheme {
                val history = remember<RecoveryHistoryState> { RecoveryHistoryState(range, payload(range, logged)) }
                history.payload = remember(history.range, logged) { payload(history.range, logged) }
                RecoveryContent(
                    selectedDate = anchor, data = detail, history = history, onBack = {},
                    onOpenMetric = { metric, window, dayAtPin -> destination = Triple(metric, window, dayAtPin) },
                    onJumpToDay = {}, onRangeChanged = { range = it }, onAskCoach = null,
                    vitals = { Radar() },
                    lastNightContext = {
                        RecoveryLastNightBlock(if (logged) night else strapOnly, zone, { _, _ -> }, {})
                    },
                )
            }
        }
        compose.onNodeWithText("78").assertIsDisplayed()
        compose.onAllNodesWithText("RECOVERY").onFirst().assertIsDisplayed()
        capture("recovery-logged-30d")
        compose.runOnIdle { logged = false }
        compose.onNodeWithText("Last night’s active load").assertDoesNotExist()
        capture("recovery-strap-only-30d")
        compose.onNodeWithText(GooseChartRange.D90.label).performClick()
        compose.onAllNodesWithText("Resting HR").onLast().performScrollTo().performClick()
        compose.runOnIdle { assertEquals(Triple(GooseMetricKey.RestingHr, GooseChartRange.D90, anchor), destination) }
    }

    @Test fun healthRowsOpenTheirOwnMetricAndRespectTheSelectedHistoryRange() {
        val oxygen = mapOf(anchor.toString() to 97.0)
        val vitals = latestVitals(days, TemperatureUnit.CELSIUS, asOfDay = anchor.toString(), hcSpo2ByDay = oxygen)
            .filter { it.key != "spo2raw" }.sortedBy { listOf("hrv", "rhr", "resp", "spo2", "skin").indexOf(it.key) }
        val model = HealthMonitorReducer.evaluate(anchor, days, vitals, spo2ToggleEnabled = true, hcSpo2ByDay = oxygen, temp = TemperatureUnit.CELSIUS)
        val bullets = buildHealthMonitorBulletMap(days, anchor, vitals, model.spo2HonestyState.state, oxygen)
        var opened: Pair<GooseMetricKey, GooseChartRange>? = null
        var tool = ""
        compose.setContent {
            GooseTheme {
                Column(Modifier.fillMaxSize().background(GooseTheme.tokens.surfaceInstrument)) {
                    GooseSubpageHeader("Health", formatGrammarDay(anchor), onBack = {}, instrumentMode = true)
                    HealthMonitorContent(
                        model, bullets, false, rememberLazyListState(), 32.dp,
                        onOpenMetric = { m, r -> opened = m to r }, onOpenLiveHrStress = { tool = "live" },
                        onOpenEcg = { tool = "ecg" }, onOpenBloodworkVault = { tool = "bloodwork" },
                        onOpenBackupExport = { tool = "export" }, onOpenStrapHub = { tool = "strap" },
                        radar = { Radar() }, liveMonitor = { LiveCardiacMonitorContent(null, false, {}) },
                        captureEntry = {}, bodyLoadEntry = {},
                    )
                }
            }
        }
        compose.onNodeWithText("VITALS IN RANGE").assertIsDisplayed()
        compose.onAllNodesWithText("Health Connect", substring = true).onFirst().assertIsDisplayed()
        capture("health-strap-only")
        compose.onNodeWithText(GooseChartRange.D14.label).performScrollTo().performClick()
        val expected = listOf(GooseMetricKey.Hrv, GooseMetricKey.RestingHr, GooseMetricKey.RespRate,
            GooseMetricKey.SpO2, GooseMetricKey.SkinTemp)
        vitals.zip(expected).forEach { (v, target) ->
            compose.onAllNodesWithText(GooseLogic.formatVitalTitle(v.label), substring = true).onFirst().performScrollTo().performClick()
            compose.runOnIdle { assertEquals(target to GooseChartRange.D14, opened) }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        listOf("CLASP ECG · 1 CH" to "ecg", "Live HR & Stress Monitor" to "live",
            "Bloodwork Biomarker Vault" to "bloodwork", "Export Local Biometric Data" to "export"
        ).forEach { (title, destination) ->
            list.performScrollToNode(hasText(title))
            compose.onNodeWithText(title).performClick()
            compose.runOnIdle { assertEquals(destination, tool) }
        }
    }

    @Test fun highStrainAloneDoesNotShowLastNightIntake() {
        val night = PkPreSleepContextSnapshot(
            day = anchor, priorEveningDay = anchor.minusDays(1), nightStartEpochSec = 100, nightEndEpochSec = 200,
            activeCompounds = emptyList(), contextTags = setOf(PkDayContextTag.HIGH_STRAIN), rhrNadirOffsetHours = 2.5,
        )
        compose.setContent { GooseTheme { RecoveryLastNightBlock(night, zone, { _, _ -> }, {}) } }
        compose.onNodeWithText("Lowest RHR offset").assertIsDisplayed()
        compose.onNodeWithText("Last night’s active load").assertDoesNotExist()
        compose.onNodeWithText("PRIOR EVENING ›").assertDoesNotExist()
        assertEquals(false, night.hasLoggedContext())
        assertEquals(true, night.copy(lastMealEpochSec = 80).hasLoggedContext())
    }

    private fun capture(name: String) {
        val dir = System.getenv("S12_SCREENS") ?: return
        compose.waitForIdle()
        val view = compose.activity.window.decorView
        val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        compose.runOnUiThread { view.draw(Canvas(bitmap)) }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }
}
