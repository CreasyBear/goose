package com.noop.ui.device

import android.app.Application
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import com.noop.CrashLog
import com.noop.biohack.format.GooseStrapState
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.today.TodayAnswer
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class GooseMoreContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule
    val compose = createComposeRule()

    private val opened = mutableListOf<String>()

    private val actions = GooseMoreActions(
        onOpenDataSources = { opened += "dataSources" }, onOpenDevices = {}, onOpenStrapHub = { opened += "strap" },
        onOpenSleepPlanner = { opened += "planner" }, onOpenWristAlerts = { opened += "wristAlerts" },
        onOpenLocalBackup = { opened += "backup" }, onOpenProfile = { opened += "profile" }, onOpenHealthMonitor = { opened += "health" },
        onOpenBehaviours = {}, onOpenBloodworkVault = { opened += "bloodwork" }, onOpenLab = { opened += "lab" },
        onOpenHealthspan = { opened += "healthspan" }, onOpenSettings = { opened += "settings" }, onOpenAbout = { opened += "about" },
        onTrySampleData = { opened += "enter" }, onExitSampleData = { opened += "exit" },
        onOpenEcg = { opened += "ecg" }, onOpenDiagnostics = { opened += "diagnostics" },
    )

    private fun show(strap: GooseStrapState = GooseStrapState.NotConnected, synced: String? = "Synced 20:40", isSample: Boolean = false) =
        compose.setContent {
            GooseTheme {
                GooseMorePage(
                    strap = strap, synced = synced, isSample = isSample, actions = actions, openStrap = { opened += "strapState" },
                    reads = MoreReads(
                        TodayAnswer.Known(0), TodayAnswer.Known(null), TodayAnswer.Failed,
                        TodayAnswer.Known(MoreReads.Trials(running = 1, startingLater = 0)), TodayAnswer.Known(CrashLog.None),
                    ),
                    settings = MoreSettings(), version = "0.3.0", today = LocalDate.of(2026, 12, 22),
                )
            }
        }

    private fun row(tag: String) = compose.onNodeWithTag(tag).also { compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasTestTag(tag)) }

    @Test
    fun theStrapRowNamesTheStateItIsGivenAndOpensWhereThatLeads() {
        show(strap = GooseStrapState.BluetoothOff)
        compose.onNodeWithText("Bluetooth off, synced 20:40").assertIsDisplayed()
        row("more.strap").performClick()
        assertEquals(listOf("strapState"), opened)
    }

    @Test
    fun everyRowOpensTheOnePageItNames() {
        show()
        val doors = listOf(
            "more.wristAlerts" to "wristAlerts", "more.ecg" to "ecg", "more.healthMonitor" to "health", "more.healthspan" to "healthspan",
            "more.sleepPlanner" to "planner", "more.bloodMarkers" to "bloodwork", "more.trials" to "lab", "more.backup" to "backup",
            "more.dataSources" to "dataSources", "more.demo" to "enter", "more.settings" to "settings", "more.profile" to "profile",
            "more.diagnostics" to "diagnostics", "more.about" to "about",
        )
        for ((tag, _) in doors) row(tag).performClick()
        assertEquals(doors.map { it.second }, opened)
    }

    @Test
    fun theSampleIsLeftHereAndNothingOutsideItCanBeReached() {
        show(isSample = true)
        for (closed in listOf("more.wristAlerts", "more.ecg", "more.backup", "more.dataSources", "more.diagnostics")) {
            compose.onAllNodesWithTag(closed).assertCountEquals(0)
        }
        row("more.demo").performClick()
        assertEquals(listOf("exit"), opened)
    }
}
