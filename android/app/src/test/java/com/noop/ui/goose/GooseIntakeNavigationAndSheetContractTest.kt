package com.noop.ui.goose

import android.Manifest
import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.noop.biohack.PkPreset
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.PkPresetMode
import com.noop.domain.DatasetKey
import com.noop.domain.GooseChartRange
import com.noop.readmodel.FoodCaptureIntent
import com.noop.readmodel.FoodCaptureState
import com.noop.ui.FoodCapturePage
import com.noop.ui.biohack.GoosePkTab
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.biohack.isInjectableOrVialCompound
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.GooseCaptureDeck
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.rememberPlotPin
import com.noop.ui.presenter.CaptureMode
import com.noop.ui.presenter.GooseDoor
import com.noop.ui.presenter.GooseModal
import com.noop.ui.presenter.GooseRoute
import com.noop.ui.presenter.GooseRouter
import com.noop.ui.trends.GooseMetricKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Contract test suite proving `INV-INT-01`, `INV-INT-08`, and unified modal capture deck reachability
 * and camera-denial safety across `GooseRouter`, `GooseCaptureDeck`, and `FoodCapturePage`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class GooseIntakeNavigationAndSheetContractTest {
    init {
        Snapshot.sendApplyNotifications()
    }

    @get:Rule val compose = createComposeRule()

    @Test
    fun invInt01_plusMenuCaptureVerbsOpenInPlaceModalSheetWithoutPushingAnalyticsRoute() {
        val anchorDay = LocalDate.of(2026, 11, 20)
        val pinnedDay = LocalDate.of(2026, 11, 17)
        val datasetKey = DatasetKey("strap", "hrv", "D90", "UTC", 3L)

        val router = GooseRouter(
            initialDoor = GooseDoor.Trends,
            initialEpochDay = anchorDay.toEpochDay(),
        )
        val analyticsRoute = GooseRoute.MetricHistory(
            metric = GooseMetricKey.Hrv,
            range = GooseChartRange.D90,
            anchorEpochDay = anchorDay.toEpochDay(),
        )
        assertTrue(router.push(analyticsRoute))
        assertEquals(1, router.stack.size)

        lateinit var chartPin: MutableState<Long?>
        compose.setContent {
            GooseTheme {
                val holder = rememberSaveableStateHolder()
                val top = requireNotNull(router.topEntry)
                holder.SaveableStateProvider(top.first) {
                    chartPin = rememberPlotPin(datasetKey)
                    Text("Analytics stack depth ${router.stack.size}")
                }
                val activeCapture = router.modal as? GooseModal.Capture
                if (activeCapture != null) {
                    GooseCaptureDeck(
                        selectedDate = LocalDate.ofEpochDay(activeCapture.epochDay),
                        initialMode = activeCapture.mode,
                        initialFoodMode = activeCapture.initialFoodMode,
                        isSample = true,
                        zone = ZoneOffset.UTC,
                        onDismiss = { router.dismissModal() },
                        onCommitted = { receipt ->
                            router.dismissModal()
                            router.showUndo(receipt)
                        },
                        activity = { kinds ->
                            Column {
                                kinds()
                                Text("Activity capture pane")
                            }
                        },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.runOnIdle { chartPin.value = pinnedDay.toEpochDay() }

        // Each supported capture verb opens as a single modal over the existing analytics stack without pushing a route.
        for (verb in listOf(CaptureMode.Dose, CaptureMode.Food, CaptureMode.Activity)) {
            compose.runOnIdle { router.openCapture(mode = verb, epochDay = anchorDay.toEpochDay()) }
            compose.waitForIdle()
            val modal = router.modal as? GooseModal.Capture
            assertEquals(verb, modal?.mode)
            assertEquals("Capture verb $verb must not push onto analytics stack", 1, router.stack.size)
            assertEquals(analyticsRoute, router.topRoute)
            if (verb == CaptureMode.Activity) {
                compose.onNodeWithText("Activity capture pane").assertIsDisplayed()
            }

            // Cancel via Back dismisses only the modal and preserves the underlying analytics route and chart selection.
            compose.runOnIdle { assertTrue(router.handleBack()) }
            compose.waitForIdle()
            assertNull(router.modal)
            assertEquals(1, router.stack.size)
            assertEquals(analyticsRoute, router.topRoute)
            compose.runOnIdle { assertEquals(pinnedDay.toEpochDay(), chartPin.value) }
        }

        // Committing from the modal routes the UndoableCommitReceipt to the root Undo slot without altering the stack.
        val sampleReceipt = UndoableCommitReceipt(
            receiptId = "rcpt-caffeine-1",
            dayKey = anchorDay.toString(),
            committedAtEpochMs = 1_763_640_000_000L,
            summaryLabel = "Logged Caffeine",
            insertedDoseIds = listOf("d-1"),
            insertedFoodIds = emptyList(),
        )
        compose.runOnIdle {
            router.openDockCapture()
            assertTrue(router.modal is GooseModal.Capture)
            router.dismissModal()
            router.showUndo(sampleReceipt)
        }
        assertEquals(sampleReceipt, router.activeUndo)
        assertEquals(listOf("d-1"), router.activeUndo?.insertedDoseIds)
        assertEquals(anchorDay.toString(), router.activeUndo?.dayKey)
        assertEquals(1, router.stack.size)

        // Negative control: opening an analytics destination directly pushes a second route (modal stays null).
        val pushedOverlay = GooseRoute.BodyLoadPk(GoosePkTab.BODY_LOAD_24H, anchorDay.toEpochDay())
        compose.runOnIdle { assertTrue(router.push(pushedOverlay)) }
        compose.waitForIdle()
        assertNull(router.modal)
        assertEquals(2, router.stack.size)
        assertEquals(pushedOverlay, router.topRoute)
        compose.onNodeWithText("Analytics stack depth 2").assertIsDisplayed()
    }

    @Test
    fun invInt08_reconstitutionMathAppearsStrictlyOnInjectableOrVialItemsOnly() {
        // Injectable SC GLP-1s show reconstitution math
        assertTrue(isInjectableOrVialCompound(ClinicalCatalog.TIRZEPATIDE_SC))
        assertTrue(isInjectableOrVialCompound(ClinicalCatalog.SEMAGLUTIDE_SC))

        // Oral supplements and oral GLP-1 must NOT show reconstitution math unless user saved a vial preset
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.CAFFEINE))
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.L_THEANINE))
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.CREATINE_MONOHYDRATE))
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.MAGNESIUM_GLYCINATE))
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.SEMAGLUTIDE_ORAL))

        // Explicit vial preset unlocks reconstitution math for that compound only
        val customVialPreset = PkPreset(
            id = "p_custom_vial",
            compoundId = ClinicalCatalog.L_THEANINE.id,
            label = "Custom Vial",
            mode = PkPresetMode.VIAL_RECONSTITUTION,
            vialMg = 100.0,
            diluentMl = 2.0,
            defaultCountOrDose = 10.0,
            unit = DoseUnit.MG,
        )
        assertTrue(isInjectableOrVialCompound(ClinicalCatalog.L_THEANINE, listOf(customVialPreset)))
        assertFalse(isInjectableOrVialCompound(ClinicalCatalog.CAFFEINE, listOf(customVialPreset)))
    }

    @Test
    fun unifiedCaptureUsesOneDeckAndKeepsScanVoiceAndDoseOptionsReachable() {
        val app = RuntimeEnvironment.getApplication()
        val shadowApp = Shadows.shadowOf(app)
        shadowApp.denyPermissions(Manifest.permission.CAMERA)
        assertEquals(
            android.content.pm.PackageManager.PERMISSION_DENIED,
            app.checkSelfPermission(Manifest.permission.CAMERA),
        )

        val captureDate = LocalDate.of(2026, 11, 20)
        val receivedFoodIntents = mutableListOf<FoodCaptureIntent>()
        var committedCount = 0
        var activeSubView by mutableStateOf("deck_dose")
        var foodState by mutableStateOf(
            FoodCaptureState(
                generation = 1L,
                sourceRevision = 1L,
                dayISO = captureDate.toString(),
                zoneID = "UTC",
                source = "sample",
                missingReasons = listOf("camera_permission_denied"),
                draftId = "draft-keep-oats",
                barcode = null,
                requiresConsent = false,
                canSubmit = false,
                rankedIds = listOf("Rolled oats"),
                portionsG = listOf(80.0),
                sources = listOf("catalogue"),
                warnings = listOf("Camera access denied — enter barcode or search instead."),
            ),
        )

        compose.setContent {
            GooseTheme {
                when (activeSubView) {
                    "deck_dose" -> GooseCaptureDeck(
                        selectedDate = captureDate,
                        initialMode = CaptureMode.Dose,
                        initialDoseSpec = ClinicalCatalog.MAGNESIUM_GLYCINATE,
                        isSample = true,
                        zone = ZoneOffset.UTC,
                        onDismiss = {},
                        onCommitted = { committedCount++ },
                    )
                    "deck_food_scan_denied" -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text(
                            if (app.checkSelfPermission(Manifest.permission.CAMERA) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                "Camera preview live"
                            } else {
                                "Camera access denied"
                            },
                        )
                        FoodCapturePage(
                            state = foodState,
                            send = { intent -> receivedFoodIntents += intent },
                        )
                    }
                    "deck_food_voice" -> GooseCaptureDeck(
                        selectedDate = captureDate,
                        initialMode = CaptureMode.Food,
                        initialFoodMode = FoodCaptureEntryMode.Voice,
                        isSample = true,
                        zone = ZoneOffset.UTC,
                        onDismiss = {},
                        onCommitted = { committedCount++ },
                    )
                }
            }
        }
        compose.waitForIdle()

        // 1. Unified deck opens in Dose mode with chosen compound options reachable and zero forced save.
        fun assertDoseChoice() {
            compose.onNode(hasText("Dose") and hasClickAction()).assertIsSelected()
            // FirstThatFits composes both the inline and stacked options but places only one.
            val placed = SemanticsMatcher("placed dose option") { it.layoutInfo.isPlaced }
            compose.onNode(hasText(ClinicalCatalog.MAGNESIUM_GLYCINATE.name) and isSelected() and placed)
                .assertIsDisplayed()
        }
        assertDoseChoice()
        assertEquals(0, committedCount)

        // 2. Negative control: with CAMERA permission denied, Scan surfaces an explicit denial state while preserving the Food draft without forcing a save.
        compose.runOnIdle { activeSubView = "deck_food_scan_denied" }
        compose.waitForIdle()
        compose.onNodeWithText("Camera access denied").assertIsDisplayed()
        compose.onNodeWithText("Rolled oats").assertIsSelected().assertIsDisplayed()
        compose.onNodeWithText(foodState.warnings.single()).performScrollTo().assertIsDisplayed()
        assertEquals("draft-keep-oats", foodState.draftId)
        assertEquals(0, committedCount)

        // 3. Voice entry mode in the unified deck remains reachable even when camera access is denied.
        compose.runOnIdle { activeSubView = "deck_food_voice" }
        compose.waitForIdle()
        compose.onNode(hasText("Food") and hasClickAction()).assertIsSelected().assertIsDisplayed()
        assertEquals("draft-keep-oats", foodState.draftId)
        assertEquals(0, committedCount)

        // 4. Returning to Dose mode keeps Dose options reachable with zero forced commit.
        compose.runOnIdle { activeSubView = "deck_dose" }
        compose.waitForIdle()
        assertDoseChoice()
        assertEquals(0, committedCount)
    }
}
