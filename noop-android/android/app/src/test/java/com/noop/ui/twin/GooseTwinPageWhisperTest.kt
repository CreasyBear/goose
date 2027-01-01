package com.noop.ui.twin

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import com.noop.biohack.twin.GooseTwinSignalSnapshot
import com.noop.biohack.twin.GooseTwinStateMachine
import com.noop.biohack.twin.TwinMachineMemory
import com.noop.biohack.twin.TwinWearStatus
import com.noop.ui.designsystem.GooseTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A host that draws the twin's whisper itself (`showsWhisperLine = false`) hears it through `onWhisper`, and the twin
 * leaves its foot line undrawn; every other host still gets the foot line and hears nothing.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp")
class GooseTwinPageWhisperTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val plan = GooseTwinStateMachine.evaluate(
        TwinMachineMemory(),
        GooseTwinSignalSnapshot(
            monotonicElapsedMs = 5_000L,
            wallEpochSec = 1_765_098_000L,
            civilDateIso = "2026-12-07",
            localMinuteOfDay = 9 * 60,
            wearStatus = TwinWearStatus.SCORED,
            chargePct = 78.0,
        ),
    ).plan

    @Test
    fun theWhisperIsReportedNotDrawnAndClearsWhenTheTwinLeaves() {
        var reported: Pair<String?, Boolean>? = null
        var shown by mutableStateOf(true)
        compose.setContent {
            GooseTheme {
                if (shown) Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                    GooseTwinDialAperture(
                        plan = plan,
                        kicker = "",
                        valueText = "",
                        compactTierText = "",
                        monoLeica1Bit = false,
                        honkSeq = 0,
                        honkBurstActive = false,
                        listState = rememberLazyListState(),
                        onHonkTap = {},
                        onScoreTap = {},
                        showHonkWhisper = true,
                        showsWhisperLine = false,
                        onWhisper = { text, isCombo -> reported = text to isCombo },
                    )
                }
            }
        }
        compose.waitForIdle()
        assertEquals(HONK_WHISPER_TEXT to false, reported)
        compose.onNodeWithText(HONK_WHISPER_TEXT).assertDoesNotExist()

        compose.runOnIdle { shown = false }
        compose.waitForIdle()
        assertEquals("a whisper never outlives its twin", null to false, reported)
    }

    @Test
    fun everyOtherHostKeepsTheFootLine() {
        compose.setContent {
            GooseTheme {
                Box(Modifier.size(TWIN_DIAL_OUTER_DP.dp)) {
                    GooseTwinDialAperture(
                        plan = plan,
                        kicker = "",
                        valueText = "",
                        compactTierText = "",
                        monoLeica1Bit = false,
                        honkSeq = 0,
                        honkBurstActive = false,
                        listState = rememberLazyListState(),
                        onHonkTap = {},
                        onScoreTap = {},
                        showHonkWhisper = true,
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(HONK_WHISPER_TEXT).assertExists()
    }
}
