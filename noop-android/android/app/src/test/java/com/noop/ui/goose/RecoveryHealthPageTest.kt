package com.noop.ui.goose

import com.noop.domain.GooseChartRange
import com.noop.domain.GooseLogic
import com.noop.ui.designsystem.GooseTheme


import com.noop.ui.HealthMonitorReducer
import com.noop.ui.trends.GooseMetricKey
import com.noop.ui.biohack.*
import com.noop.ui.recovery.*
import com.noop.ui.strain.*
import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import com.noop.biohack.PkDayContextTag
import com.noop.biohack.PkPreSleepContextSnapshot
import com.noop.ui.recovery.HealthScreenContent
import com.noop.ui.recovery.DeviationRadarController
import com.noop.ui.recovery.LiveCardiacMonitorContent
import com.noop.ui.trends.buildHealthMonitorBulletMap
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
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

    @Test fun recoveryChangesItsRangeAndOpensANightAndAMeasurement() {
        var range: GooseChartRange? = null
        var chosen: LocalDate? = null
        var opened: GooseMetricKey? = null
        compose.setContent {
            GooseTheme {
                RecoveryContent(
                    RecoveryPageFixture.page(), RecoveryActions(select = { chosen = it }, openMetric = { opened = it }), onRangeChanged = { range = it },
                )
            }
        }
        compose.onNodeWithText("90 nights").performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(GooseChartRange.D90, range) }
        compose.onNodeWithContentDescription("Previous day").performClick()
        compose.runOnIdle { assertEquals(RecoveryPageFixture.date.minusDays(1), chosen) }
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText("Resting heart rate", substring = true))
        compose.onAllNodesWithText("Resting heart rate", substring = true).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        compose.runOnIdle { assertEquals(GooseMetricKey.RestingHr, opened) }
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
                val radar = remember { GooseDeviationRadarMath.evaluate(anchor, days, temp = TemperatureUnit.CELSIUS) }
                HealthScreenContent(
                    selectedDate = anchor, model = model, bullets = bullets, hasRawSpo2 = false,
                    radarController = DeviationRadarController(radar, false, false, TemperatureUnit.CELSIUS, {}, {}),
                    listState = rememberLazyListState(), onBack = {},
                    onOpenMetric = { m, r -> opened = m to r }, onOpenLiveHrStress = { tool = "live" },
                    onOpenEcg = { tool = "ecg" }, onOpenBloodworkVault = { tool = "bloodwork" },
                    onOpenBackupExport = { tool = "export" }, onOpenStrapHub = { tool = "strap" },
                    liveMonitor = { LiveCardiacMonitorContent(null, false, {}) },
                    captureEntry = {}, bodyLoad = {},
                )
            }
        }
        compose.onNodeWithText("Vitals in range", ignoreCase = true).assertIsDisplayed()
        compose.onAllNodesWithText("Health Connect", substring = true).onFirst().assertIsDisplayed()
        capture("health-strap-only")
        compose.onNodeWithText("Deviation settings").performClick()
        compose.onNodeWithText(GooseChartRange.D14.label).performClick()
        compose.onNodeWithContentDescription("Close drawer").performClick()
        val expected = listOf(
            "HRV · RMSSD" to GooseMetricKey.Hrv, "Resting HR" to GooseMetricKey.RestingHr,
            GooseLogic.formatVitalTitle(vitals.single { it.key == "resp" }.label) to GooseMetricKey.RespRate, "SpO₂ · HC" to GooseMetricKey.SpO2,
            "Skin temp" to GooseMetricKey.SkinTemp,
        )
        expected.forEach { (label, target) ->
            compose.onNodeWithText(label, ignoreCase = true).performScrollTo().performClick()
            compose.runOnIdle { assertEquals(target to GooseChartRange.D14, opened) }
        }
        val list = compose.onNode(hasScrollToIndexAction())
        listOf(com.noop.mgcore.EcgHonestyContract.CHANNEL to "ecg", "Live HR & Stress Monitor" to "live",
            "Bloodwork Biomarker Vault" to "bloodwork", "Strap hub" to "strap", "Export Local Biometric Data" to "export"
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
