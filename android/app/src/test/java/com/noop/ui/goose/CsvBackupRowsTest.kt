package com.noop.ui.goose

import com.noop.ui.designsystem.GooseSurface
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.Tier
import com.noop.ui.designsystem.Wash

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import com.noop.ingest.DoseCsvSnapshot
import com.noop.ui.device.CsvSummaryExport
import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w390dp-h840dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CsvBackupRowsTest {
    init { Snapshot.sendApplyNotifications() }
    @get:Rule val compose = createComposeRule()

    @Test fun plainArchiveIsImmediateAndOnlyAnExplicitSelectionAddsDoses() {
        val snapshot = DoseCsvSnapshot.from(listOf(
            """{"id":"one","compoundName":"Tea","takenAtEpochSec":0}""",
            """{"id":"two","compoundName":"Tea","takenAtEpochSec":86400}""",
        ), ZoneOffset.UTC)
        val choices = mutableListOf<String?>()
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            var included by remember { mutableStateOf(false) }
            GooseTheme {
                Column {
                    GooseSurface(tier = Tier.Slab, wash = Wash.None, cornerMark = false) {
                        Column {
                            CsvSummaryExport(false, included, Result.success(snapshot), { included = it }, choices::add)
                        }
                    }
                }
            }
        }
        val export = compose.onNodeWithText("Export CSV summary")
        compose.onNodeWithText("Include doses").assertDoesNotExist()
        export.performSemanticsAction(SemanticsActions.OnClick)
        compose.onNodeWithText("Export options").performSemanticsAction(SemanticsActions.OnClick)
        val toggle = compose.onNodeWithText("Include doses")
        toggle.assertIsOff()
        capture(view, "dose-option-off")
        toggle.performSemanticsAction(SemanticsActions.OnClick)
        toggle.assertIsOn()
        compose.onNodeWithText("2 entries · 1 Jan 1970 – 2 Jan 1970").assertIsDisplayed()
        capture(view, "dose-option-on")
        export.performSemanticsAction(SemanticsActions.OnClick)
        toggle.performSemanticsAction(SemanticsActions.OnClick)
        export.performSemanticsAction(SemanticsActions.OnClick)
        assertEquals(listOf(null, snapshot.digest, null), choices)
    }

    private fun capture(view: View, name: String) {
        val dir = System.getenv("GOOSE_S8_SCREENSHOTS") ?: return
        val image = compose.runOnIdle {
            Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }
        }
        File(dir, "$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
