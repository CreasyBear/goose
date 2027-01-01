package com.noop.ui.trends

import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.noop.data.GoldenSnapshotContract
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import java.io.File
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Trends rows that look tappable act: a tap on each calls the action its caller passes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h857dp-280dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TrendsInstrumentRowsTest {
    @get:Rule val compose = createComposeRule()

    private val dates = GooseDateFormats(locale = Locale.US)

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return dir
    }

    private val golden = GoldenSnapshotContract.decode(File(repoRoot(), "spec/golden-snapshots/05_late_night_0215_log.json").readText())
    private val history = TrendsHistory.fromGolden(golden)
    private val model = ExposurePhysiologyModel.fromGolden(golden.trends, 21, history.compounds, history.calibration.isCalibrated)

    @Test
    fun theShiftRowOpensTheShiftItNames() {
        var opened = 0
        val note = "Shift detected · HRV +8 ms"
        compose.setContent {
            GooseTheme {
                ExposurePhysiologyInstrument(model, dates, onSelectWindow = {}, shiftNote = note, onOpenShift = { opened++ }, onOpenDeltas = {})
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText(note).performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(1, opened)
    }

    @Test
    fun theHeartRateTimingRowOpensTheTimingDetail() {
        var opened = 0
        compose.setContent {
            GooseTheme {
                AlignedNightsInstrument(history, selected = null, onSelect = {}, dates = dates, onOpenHeartRateTiming = { opened++ })
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Heart-rate timing by night").performSemanticsAction(SemanticsActions.OnClick)
        compose.waitForIdle()
        assertEquals(1, opened)
    }
}
