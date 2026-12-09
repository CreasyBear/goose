package com.noop.ui.goose


import com.noop.ui.today.CaptureOptionPrompt
import com.noop.ui.today.FoodEditorWriteStatus
import com.noop.ui.biohack.*

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import com.noop.biohack.DoseEvent
import java.io.File
import java.time.ZoneOffset
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.ParameterizedRobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(ParameterizedRobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w360dp-h780dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DoseGoldenTest(private val font: Float) {
    companion object {
        @JvmStatic @ParameterizedRobolectricTestRunner.Parameters(name = "font={0}")
        fun scales() = listOf(arrayOf(1f), arrayOf(2f))
    }

    private val initialFont = org.robolectric.RuntimeEnvironment.getFontScale()
    init {
        if (System.getenv("NOOP_DOSE_GOLDENS") != null) org.robolectric.RuntimeEnvironment.setFontScale(font)
        Snapshot.sendApplyNotifications()
    }
    @org.junit.After fun restoreFont() = org.robolectric.RuntimeEnvironment.setFontScale(initialFont)
    @get:Rule val compose = createComposeRule()

    @Test fun doseSurfaces() {
        val mode = System.getenv("NOOP_DOSE_GOLDENS")
        assumeNotNull(mode)
        val resources = File(checkNotNull(System.getProperty("noop.mainJavaRoot")), "../../test/resources/dose-goldens")
        val dose = DoseEvent("D", "caffeine", "Caffeine", 96.0, 60780, 5.5, note = "Focused")
        val details = listOf(DoseDetailState.Loading, DoseDetailState.Empty, DoseDetailState.Unavailable("D"),
            DoseDetailState.Failed, DoseDetailState.Partial(dose, "Sleep data is unavailable."))
        val panel = mutableStateOf(0)
        val receipt = UndoableCommitReceipt("R", "2026-12-02", System.currentTimeMillis(),
            summaryLabel = "Logged Caffeine", insertedDoseIds = listOf("D"), insertedFoodIds = emptyList())
        val option = receipt.copy(receiptId = "option").also { it.recoveryMessage = "Preset was not saved." }
        val primary = receipt.copy().also { it.pendingOption = option }
        val picker = DoseLoggerController.decodeState("{}", com.noop.biohack.pk.PkCompoundCatalog.CAFFEINE, 60780L)
        picker.searchQuery = "Coffee"
        var selectedId: String? = null
        lateinit var view: View
        compose.setContent {
            view = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, font)) {
                GooseTheme {
                    Column(Modifier.fillMaxSize()) {
                        when (panel.value) {
                            in details.indices -> DoseDetailContent(details[panel.value], ZoneOffset.UTC, onEvent = {})
                            5 -> DoseWriteStatus(DoseWriteState.Pending)
                            6 -> DoseWriteStatus(DoseWriteState.Failed("The original supply debit is unknown.", true)) {}
                            7 -> IntakeUndoHost(receipt, undoInFlight = true, onUndo = {}, onExpired = {})
                            8 -> IntakeUndoHost(receipt, undoInFlight = false, onUndo = {}, onExpired = {})
                            9 -> DoseCompoundSearchAndCabinetBlock(picker, emptySet(), { selectedId = it.id }, {})
                            10 -> CaptureOptionPrompt(primary) {}
                            11 -> FoodEditorWriteStatus(DoseWriteState.Pending) {}
                            else -> FoodEditorWriteStatus(DoseWriteState.Failed("Meal unavailable")) {}
                        }
                    }
                }
            }
        }
        val names = listOf("loading", "empty", "unavailable", "failed", "partial", "pending", "unknown-stock", "undoing", "retry",
            "coffee-result", "retry-preset", "food-saving", "food-write-failed")
        for ((i, name) in names.withIndex()) {
            compose.runOnIdle {
                Snapshot.withMutableSnapshot {
                    receipt.recoveryMessage = "Undo needs to finish."
                    panel.value = i
                }
            }
            val image = compose.runOnIdle {
                val surface = if (i in 10..12) android.view.inspector.WindowInspector.getGlobalWindowViews().last { it.isShown } else view
                Bitmap.createBitmap(surface.width, surface.height, Bitmap.Config.ARGB_8888).also { surface.draw(Canvas(it)) }
            }
            assertTrue("Missing rendered content for $name", (0 until image.height step 5).any { y ->
                (0 until image.width step 5).any { x -> image.getPixel(x, y) != image.getPixel(0, 0) }
            })
            if (font == 2f && i in 10..12) {
                val smaller = BitmapFactory.decodeFile(File(resources, "${name}-1x.png").path)
                assertTrue("The dialog must use the configured font size for $name", !image.sameAs(smaller))
            }
            if (name == "coffee-result") {
                compose.onNodeWithText("Coffee · Caffeine").performClick()
                assertTrue(selectedId == com.noop.biohack.pk.PkCompoundCatalog.CAFFEINE.id)
            }
            val file = File(resources, "${name}-${font.toInt()}x.png")
            if (mode == "record") {
                file.parentFile!!.mkdirs()
                file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            } else {
                val expected = checkNotNull(BitmapFactory.decodeFile(file.path)) { "Missing golden ${file.name}" }
                assertTrue("Pixel mismatch for ${file.name}", image.sameAs(expected))
            }
        }
    }
}
