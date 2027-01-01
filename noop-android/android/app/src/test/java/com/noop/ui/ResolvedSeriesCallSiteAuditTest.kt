package com.noop.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import com.noop.TestBleApplication
import com.noop.data.DailyMetric
import com.noop.data.MetricSeriesRow
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.ui.designsystem.CoreText
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.GooseType
import java.lang.reflect.Proxy
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * #172 / #175 behavioral verification: a mounted UI resolved-series consumer threading `strapDeviceId`
 * follows active strap switches across distinct current-day readings and reports missing when the
 * newly selected strap lacks a current-day row rather than leaking the previous strap's value.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = TestBleApplication::class)
class ResolvedSeriesCallSiteAuditTest {

    @get:Rule val compose = createComposeRule()

    private fun buildRepo(rowsProvider: () -> List<MetricSeriesRow>): WhoopRepository {
        val dao = Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "metricSeries" -> {
                    val deviceId = args[0] as String
                    val key = args[1] as String
                    val lo = args[2] as String
                    val hi = args[3] as String
                    rowsProvider()
                        .filter { it.deviceId == deviceId && it.key == key && it.day >= lo && it.day <= hi }
                        .sortedBy { it.day }
                }
                "dailyMetricsRange" -> emptyList<DailyMetric>()
                else -> throw UnsupportedOperationException("Unexpected DAO call ${method.name}")
            }
        } as WhoopDao
        // Only the in-memory DAO runs here. Keep its reads in the effect's turn so Compose
        // idleness includes the selected strap's result, including the empty revision.
        return WhoopRepository(dao).apply { ioDispatcher = kotlinx.coroutines.Dispatchers.Unconfined }
    }

    @Test
    fun everyUiResolvedSeriesCallThreadsTheActiveStrapId() {
        val todayIso = "2026-12-16"
        val strapA = "whoop-strap-alpha"
        val strapB = "whoop-strap-bravo"

        var currentRows by mutableStateOf(
            listOf(
                MetricSeriesRow(deviceId = "$strapA-noop", day = todayIso, key = "rhr", value = 51.0),
                MetricSeriesRow(deviceId = "$strapB-noop", day = todayIso, key = "rhr", value = 64.0),
                // Older canonical day that must not fill todayIso.
                MetricSeriesRow(deviceId = "my-whoop-noop", day = "2026-12-10", key = "rhr", value = 58.0),
            ),
        )
        val repo = buildRepo { currentRows }
        var activeStrapId by mutableStateOf(strapA)
        var revision by mutableStateOf(0)

        compose.setContent {
            GooseTheme {
                var resolution by remember(activeStrapId, revision) { mutableStateOf<WhoopRepository.MetricSeriesResolution?>(null) }
                LaunchedEffect(activeStrapId, revision) {
                    resolution = repo.resolvedSeries(
                        key = "rhr",
                        preferredSource = WhoopRepository.WHOOP_SOURCE,
                        from = "2026-12-01",
                        to = todayIso,
                        strapDeviceId = activeStrapId,
                    )
                }
                val todayPoint = resolution?.points?.firstOrNull { it.day == todayIso }
                Column {
                    CoreText(
                        text = if (resolution == null) "Loading RHR" else
                            todayPoint?.let { "RHR ${it.value.toInt()} bpm · ${it.source}" } ?: "RHR — · missing",
                        role = GooseType.RowTitle,
                    )
                }
            }
        }
        compose.waitForIdle()

        // Positive: initial strap A displays 51 bpm + strap A provenance; switching to strap B updates both to 64 bpm + strap B.
        compose.onNodeWithText("RHR 51 bpm · $strapA-noop").assertIsDisplayed()

        compose.runOnIdle { activeStrapId = strapB }
        compose.waitForIdle()
        compose.onNodeWithText("RHR 64 bpm · $strapB-noop").assertIsDisplayed()
        compose.onAllNodesWithText("RHR 51 bpm", substring = true).assertCountEquals(0)

        // Negative control: remove the newly selected strap's current-day row; consumer marks missing rather than showing 51 bpm.
        compose.runOnIdle {
            currentRows = currentRows.filterNot { it.deviceId == "$strapB-noop" && it.day == todayIso }
            revision += 1
        }
        compose.waitForIdle()
        compose.onNodeWithText("RHR — · missing").assertIsDisplayed()
        compose.onAllNodesWithText("51 bpm", substring = true).assertCountEquals(0)
        compose.onAllNodesWithText("64 bpm", substring = true).assertCountEquals(0)
    }
}
