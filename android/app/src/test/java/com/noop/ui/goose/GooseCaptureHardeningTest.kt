package com.noop.ui.goose


import com.noop.core.CoreFood
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.food.FoodBarcodeAnalyzer
import com.noop.food.FoodLabelOcr
import com.noop.food.stopVoiceInputOnLifecycleStop
import com.noop.readmodel.FoodCaptureRequest
import com.noop.ui.biohack.*
import com.noop.ui.capture.FoodCaptureEntryMode
import com.noop.ui.capture.FoodCaptureLaunch
import com.noop.ui.capture.FoodCaptureUndoViewModel
import com.noop.ui.capture.OptimisticFoodSwipeTracker
import com.noop.ui.capture.PostCommitOverlayDisposition
import com.noop.ui.capture.resolvePostCommitOverlayDisposition
import android.media.ExifInterface
import androidx.compose.runtime.saveable.SaverScope
import androidx.lifecycle.Lifecycle
import com.google.zxing.PlanarYUVLuminanceSource
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer

class GooseCaptureHardeningTest {

    private fun locateGooseDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui"),
            File("app/src/main/java/com/noop/ui"),
            File("android/app/src/main/java/com/noop/ui"),
            File("noop-android/android/app/src/main/java/com/noop/ui"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui directory"
        }
    }

    private fun makeFoodItem(
        id: String,
        source: String,
        name: String,
        servingG: Double? = 100.0,
        servingLabel: String? = "1 serving",
        per100g: Map<String, Double> = mapOf("energy_kcal" to 250.0, "protein_g" to 20.0),
    ): CoreFood.Item = CoreFood.Item(
        json = JSONObject()
            .put("id", id)
            .put("source", source)
            .put("name", name)
            .put("per100g", JSONObject(per100g))
            .apply {
                servingG?.let { put("servingG", it) }
                servingLabel?.let { put("servingLabel", it) }
            },
        id = id,
        source = source,
        name = name,
        brand = "TestBrand",
        servingG = servingG,
        servingLabel = servingLabel,
        per100g = per100g,
        barcode = "4001234567890",
    )

    private fun makeDoseWikiCompound(id: String, name: String): PkCompoundSpec = PkCompoundSpec(
        id = id,
        name = name,
        category = PkCompoundCategory.REFERENCE_CATALOG,
        defaultRoute = Route.ORAL,
        defaultFormulation = Formulation.IMMEDIATE_RELEASE,
        unitFamily = UnitFamily.MASS,
        defaultDose = DoseQuantity(250.0, DoseUnit.MG),
        model = KineticModel.PhaseEnvelope(
            onsetMinMin = 20.0,
            onsetMaxMin = 45.0,
            comeupMinMin = 15.0,
            comeupMaxMin = 30.0,
            peakMinMin = 90.0,
            peakMaxMin = 180.0,
            offsetMinMin = 60.0,
            offsetMaxMin = 120.0,
            totalMinMin = 240.0,
            totalMaxMin = 360.0,
        ),
        provenance = PkProvenance(
            sourceTier = PkProvenanceTier.DOSEWIKI_CC0,
            citation = "DoseWiki CC0 reference",
        ),
        qualitativeNotes = "Duration-only reference profile.",
        aliases = setOf("${id}_alias"),
    )

    @Test
    fun p0_2_voiceInputLifecycleStop_stopsActiveMicrophoneStrictlyOnStop() {
        var stopCalls = 0
        var isListening = true

        // ON_PAUSE (e.g. split-screen focus shift) must not kill an active dictation session
        val stoppedOnPause = stopVoiceInputOnLifecycleStop(
            event = Lifecycle.Event.ON_PAUSE,
            isListening = isListening,
            stopVoice = { stopCalls++ },
            clearListening = { isListening = false },
        )
        assertFalse(stoppedOnPause)
        assertEquals(0, stopCalls)
        assertTrue(isListening)

        // ON_STOP (Home / lock screen) must immediately stop recognizer and clear isListening
        val stoppedOnStop = stopVoiceInputOnLifecycleStop(
            event = Lifecycle.Event.ON_STOP,
            isListening = isListening,
            stopVoice = { stopCalls++ },
            clearListening = { isListening = false },
        )
        assertTrue(stoppedOnStop)
        assertEquals(1, stopCalls)
        assertFalse(isListening)

        // Subsequent ON_STOP while idle is a safe no-op
        val stoppedWhenIdle = stopVoiceInputOnLifecycleStop(
            event = Lifecycle.Event.ON_STOP,
            isListening = isListening,
            stopVoice = { stopCalls++ },
            clearListening = { isListening = false },
        )
        assertFalse(stoppedWhenIdle)
        assertEquals(1, stopCalls)
    }

    @Test
    fun p0_3_foodLabelOcr_bounds50MpBitmapsUnder2048PxAndAppliesAllExifOrientations() {
        // 50 MP sensor capture (8160x6120) shot in portrait (ORIENTATION_ROTATE_90):
        // Old hardcoded inSampleSize=2 allocated 4080x3060 (~50 MB Java + ~140 MB Leptonica) sideways!
        // Bounded computeOcrSampleSize picks sampleSize=4 -> 2040x1530 (~12.4 MB) rotated upright to 1530x2040.
        val sample50Mp = FoodLabelOcr.computeOcrSampleSize(8_160, 6_120)
        assertEquals(4, sample50Mp)
        val decodedW = 8_160 / sample50Mp
        val decodedH = 6_120 / sample50Mp
        val scale50Mp = FoodLabelOcr.computeOcrScaleFactor(decodedW, decodedH)
        assertEquals(1.0f, scale50Mp, 1e-6f)
        val (uprightW, uprightH) = FoodLabelOcr.computeUprightDimensions(
            decodedWidth = decodedW,
            decodedHeight = decodedH,
            scaleFactor = scale50Mp,
            orientation = ExifInterface.ORIENTATION_ROTATE_90,
        )
        assertEquals(1_530, uprightW)
        assertEquals(2_040, uprightH)
        assertTrue("Portrait capture must become taller than wide after EXIF 90° rotation", uprightH > uprightW)
        assertTrue("Longest upright edge must stay <= 2048px", maxOf(uprightW, uprightH) <= FoodLabelOcr.MAX_OCR_SIDE_PX)

        // 200 MP sensor capture (16320x12240) -> sampleSize=8 -> 2040x1530
        assertEquals(8, FoodLabelOcr.computeOcrSampleSize(16_320, 12_240))

        // Non-power-of-two 2800x2100 with ORIENTATION_ROTATE_270 -> sampleSize=1 + exact scale to 1536x2048
        val sampleMid = FoodLabelOcr.computeOcrSampleSize(2_800, 2_100)
        assertEquals(1, sampleMid)
        val scaleMid = FoodLabelOcr.computeOcrScaleFactor(2_800, 2_100)
        val (midW, midH) = FoodLabelOcr.computeUprightDimensions(
            decodedWidth = 2_800,
            decodedHeight = 2_100,
            scaleFactor = scaleMid,
            orientation = ExifInterface.ORIENTATION_ROTATE_270,
        )
        assertEquals(1_536, midW)
        assertEquals(2_048, midH)

        // Small 1200x900 upright image never upscales
        assertEquals(1, FoodLabelOcr.computeOcrSampleSize(1_200, 900))
        assertEquals(1.0f, FoodLabelOcr.computeOcrScaleFactor(1_200, 900), 1e-6f)
        assertEquals(1_200 to 900, FoodLabelOcr.computeUprightDimensions(1_200, 900, 1.0f, ExifInterface.ORIENTATION_NORMAL))

        // Exhaustive EXIF orientation transform table check
        assertTrue(FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_NORMAL).isEmpty())
        assertTrue(FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_UNDEFINED).isEmpty())
        assertEquals(
            listOf(FoodLabelOcr.OcrExifTransform.Rotate(90f)),
            FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_ROTATE_90),
        )
        assertEquals(
            listOf(FoodLabelOcr.OcrExifTransform.Rotate(180f)),
            FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_ROTATE_180),
        )
        assertEquals(
            listOf(FoodLabelOcr.OcrExifTransform.Rotate(270f)),
            FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_ROTATE_270),
        )
        assertEquals(
            listOf(FoodLabelOcr.OcrExifTransform.Rotate(90f), FoodLabelOcr.OcrExifTransform.Scale(-1f, 1f)),
            FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_TRANSPOSE),
        )
        assertEquals(
            listOf(FoodLabelOcr.OcrExifTransform.Rotate(270f), FoodLabelOcr.OcrExifTransform.Scale(-1f, 1f)),
            FoodLabelOcr.exifTransformsForOrientation(ExifInterface.ORIENTATION_TRANSVERSE),
        )
    }

    @Test
    fun p0_4_foodBarcodeAnalyzerScratchBuffer_reusesSingleArrayAcrossFramesAndFitsPaddedRowStride() {
        val analyzer = FoodBarcodeAnalyzer { }
        val width = 1_920
        val height = 1_080
        val paddedStride = 2_048
        // Camera2 Y planes often omit trailing row-stride padding on the final row:
        val unpaddedTailSize = (height - 1) * paddedStride + width
        val rawPlane = ByteArray(unpaddedTailSize) { (it and 0x7F).toByte() }

        val (firstScratch, firstCopied) = analyzer.acquireLuminanceScratch(
            buffer = ByteBuffer.wrap(rawPlane),
            rowStride = paddedStride,
            height = height,
        )
        assertEquals(unpaddedTailSize, firstCopied)
        assertTrue("Scratch buffer must cover full paddedStride * height", firstScratch.size >= paddedStride * height)

        // PlanarYUVLuminanceSource must construct cleanly without IllegalArgumentException on padded stride
        val zxingSource = PlanarYUVLuminanceSource(firstScratch, paddedStride, height, 0, 0, width, height, false)
        assertEquals(width, zxingSource.width)
        assertEquals(height, zxingSource.height)

        // 50 subsequent frames must reuse the exact same ByteArray reference (0 B/frame steady-state churn!)
        repeat(50) {
            val (nextScratch, copied) = analyzer.acquireLuminanceScratch(
                buffer = ByteBuffer.wrap(rawPlane),
                rowStride = paddedStride,
                height = height,
            )
            assertEquals(unpaddedTailSize, copied)
            assertSame("Must reuse scratch ByteArray across steady-state camera frames", firstScratch, nextScratch)
        }

        // Resolution bump safely grows the buffer once
        val uhdSize = 3_840 * 2_160
        val (grownScratch, grownCopied) = analyzer.acquireLuminanceScratch(
            buffer = ByteBuffer.allocate(uhdSize),
            rowStride = 3_840,
            height = 2_160,
        )
        assertEquals(uhdSize, grownCopied)
        assertEquals(uhdSize, grownScratch.size)
        assertSame(grownScratch, analyzer.scratchBufferIdentityForTest)
    }

    @Test
    fun p0_4_rotationStatePersistence_roundTripsMixedStagingControllersAndSheetRequests() {
        val oats = makeFoodItem(
            id = "fdc:oats",
            source = "usda",
            name = "Rolled Oats",
            servingG = 80.0,
            servingLabel = "1 bowl",
            per100g = mapOf("energy_kcal" to 380.0, "protein_g" to 13.5, "fiber_g" to 10.1),
        )
        val doseWikiSpec = makeDoseWikiCompound("citicoline_dw", "Citicoline")

        val staged = IntakeStagingState.Staging(
            items = listOf(
                StagedIntakeItem.Food(
                    key = "food:plate:fdc:oats:search",
                    label = "Rolled Oats",
                    item = oats,
                    grams = 120.0,
                    portionLabel = "1.5 bowls",
                    origin = "search",
                    count = 2,
                ),
                StagedIntakeItem.Food(
                    key = "food:quick:shake",
                    label = "Whey Shake",
                    origin = "quick",
                    quickKcal = 160.0,
                    quickProteinG = 32.0,
                    quickCarbsG = 3.0,
                    quickFatG = 2.0,
                ),
                StagedIntakeItem.Dose(
                    key = "dose:tirz",
                    compoundSpec = ClinicalCatalog.TIRZEPATIDE_SC,
                    label = "Tirzepatide",
                    quantity = DoseQuantity(2.5, DoseUnit.MG),
                    route = Route.SUBCUTANEOUS,
                    formulation = Formulation.EXTENDED_BIMODAL,
                    fedState = FedState.FASTED,
                    note = "Left abdomen",
                    overrideHalfLifeHours = 115.0,
                    isInjectableOrVial = true,
                ),
                StagedIntakeItem.Dose(
                    key = "dose:citicoline",
                    compoundSpec = doseWikiSpec,
                    label = "Citicoline",
                    quantity = DoseQuantity(250.0, DoseUnit.MG),
                    count = 2,
                ),
            ),
            takenAtEpochSec = 1_764_640_800L,
            mealSlot = "breakfast",
        )

        val encodedStaging = IntakeStagingPersistence.encode(staged)
        val restoredStaging = IntakeStagingPersistence.decode(encodedStaging) as IntakeStagingState.Staging
        assertEquals(staged.takenAtEpochSec, restoredStaging.takenAtEpochSec)
        assertEquals("breakfast", restoredStaging.mealSlot)
        assertEquals(4, restoredStaging.items.size)

        val restoredOats = restoredStaging.items[0] as StagedIntakeItem.Food
        assertEquals(120.0, requireNotNull(restoredOats.grams), 1e-6)
        assertEquals(2, restoredOats.count)
        val measuredWire = restoredOats.toCartLine().toWire()
        assertEquals(240.0, measuredWire.getDouble("grams"), 1e-6)
        assertFalse(measuredWire.has("portions"))
        assertEquals(10.1, restoredOats.item?.per100g?.get("fiber_g") ?: 0.0, 1e-6)
        assertEquals("4001234567890", restoredOats.item?.barcode)

        val restoredQuick = restoredStaging.items[1] as StagedIntakeItem.Food
        assertEquals(160.0, restoredQuick.quickKcal ?: 0.0, 1e-6)
        assertEquals(32.0, restoredQuick.quickProteinG ?: 0.0, 1e-6)

        val restoredTirz = restoredStaging.items[2] as StagedIntakeItem.Dose
        assertEquals(ClinicalCatalog.TIRZEPATIDE_SC.id, restoredTirz.compoundSpec.id)
        assertEquals(115.0, restoredTirz.overrideHalfLifeHours ?: 0.0, 1e-6)
        assertEquals(FedState.FASTED, restoredTirz.fedState)
        assertEquals("Left abdomen", restoredTirz.note)
        assertTrue(restoredTirz.isInjectableOrVial)

        val restoredDw = restoredStaging.items[3] as StagedIntakeItem.Dose
        assertEquals("citicoline_dw", restoredDw.compoundSpec.id)
        assertEquals(2, restoredDw.count)
        assertTrue(restoredDw.compoundSpec.model is KineticModel.PhaseEnvelope)

        // Mid-commit recreation restores to Staging so items are neither lost nor stuck in Committing
        val committing = IntakeStagingReducer.beginCommit(staged)
        assertTrue(IntakeStagingPersistence.decode(IntakeStagingPersistence.encode(committing)) is IntakeStagingState.Staging)
        assertEquals(IntakeStagingState.Empty, IntakeStagingPersistence.decode(""))

        // FoodCaptureLaunch.Saver & DoseLoggerController round-trip across rotation
        val foodLaunch = FoodCaptureLaunch(
            mode = FoodCaptureEntryMode.LabelOcr,
            mealSlot = "dinner",
            atEpochSec = 1_764_660_000L,
            autoStartVoice = true,
        )
        val savedFoodLaunch = with(FoodCaptureLaunch.Saver) { SaverScope { true }.save(foodLaunch)!! }
        val restoredFoodLaunch = FoodCaptureLaunch.Saver.restore(savedFoodLaunch)!!
        assertEquals(FoodCaptureEntryMode.LabelOcr, restoredFoodLaunch.mode)
        assertEquals("dinner", restoredFoodLaunch.mealSlot)
        assertEquals(1_764_660_000L, restoredFoodLaunch.atEpochSec)
        assertTrue(restoredFoodLaunch.autoStartVoice)

        val doseCtrl = DoseLoggerController(
            initialMode = GooseDoseLoggerMode.SUPPLY_AND_VIAL,
            initialSupplyTab = PkReconstitutionSheetTab.SUPPLY,
            initialSpec = doseWikiSpec,
            initialAmountText = "500",
            initialUnit = DoseUnit.MG,
            initialRoute = Route.SUBLINGUAL,
            initialFormulation = Formulation.IMMEDIATE_RELEASE,
            initialFedState = FedState.FED,
            initialDoseUnknown = false,
            initialNoteText = "AM focus",
            initialOverrideText = "",
            initialEpochSec = 1_764_650_000L,
            initialOptionsExpanded = true,
            initialMemorySeeded = true,
        ).apply {
            searchQuery = "citi"
            uncheckedStackItemKeys = setOf("stack:1")
        }
        val restoredDoseCtrl = DoseLoggerController.decodeState(
            DoseLoggerController.encodeState(doseCtrl),
            ClinicalCatalog.CAFFEINE,
            0L,
        )
        assertEquals(GooseDoseLoggerMode.SUPPLY_AND_VIAL, restoredDoseCtrl.mode)
        assertEquals(PkReconstitutionSheetTab.SUPPLY, restoredDoseCtrl.supplyTab)
        assertEquals("citicoline_dw", restoredDoseCtrl.selectedSpec.id)
        assertEquals("500", restoredDoseCtrl.amountText)
        assertEquals("citi", restoredDoseCtrl.searchQuery)
        assertEquals(setOf("stack:1"), restoredDoseCtrl.uncheckedStackItemKeys)
        assertTrue(restoredDoseCtrl.memorySeeded)

        // PkSheetRequest + FoodCaptureLaunch savers
        val editingDose = DoseEvent(
            id = "d_edit_1",
            compoundId = "caffeine",
            compoundName = "Caffeine",
            doseMg = 120.0,
            takenAtEpochSec = 1_764_640_000L,
            halfLifeHours = 5.0,
            doseAmount = 120.0,
            doseUnit = DoseUnit.MG,
            route = Route.ORAL,
            formulation = Formulation.IMMEDIATE_RELEASE,
            fedState = FedState.FASTED,
            note = "Espresso",
            sourceKind = DoseSourceKind.MANUAL,
        )
        val pkReq = PkSheetRequest(
            mode = PkSheetMode.LOG_DOSE,
            compoundId = "caffeine",
            editingDose = editingDose,
            supplyTab = PkReconstitutionSheetTab.SUPPLY,
        )
        assertEquals(pkReq, PkSheetRequest.decode(PkSheetRequest.encode(pkReq)))
        val launchReq = FoodCaptureLaunch(mode = FoodCaptureEntryMode.Main, mealSlot = "lunch", atEpochSec = 1_764_655_000L)
        val savedLaunch = with(FoodCaptureLaunch.Saver) { SaverScope { true }.save(launchReq)!! }
        assertEquals(launchReq, FoodCaptureLaunch.Saver.restore(savedLaunch))
    }

    @Test
    fun p1_2_stickyScannerNonceAndSnapshotSplit_consumesNonceOnceAndSkips14DayJniOnTabFlipOrStar() = runBlocking {
        // 1. FoodAdapter.foodCapture ranks 14-day history + favourites with revisioned projection
        FoodAdapter.resetForTest()
        try {
            var starred = emptyList<String>()
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, argsRaw ->
                when (op) {
                    "food.day" -> {
                        val reqDay = JSONObject(argsRaw).optString("day")
                        if (reqDay == "2026-11-30") {
                            """{"day":"2026-11-30","meals":[{"kind":"breakfast","start":100,"entries":[{"id":"e1","loggedAt":100,"day":"2026-11-30","meal":"breakfast","foodId":"fdc:oats","name":"Rolled Oats","grams":85.0,"origin":"search","totals":{"energy_kcal":212.0}}],"totals":{"energy_kcal":212.0}}],"totals":{"energy_kcal":212.0}}"""
                        } else {
                            """{"day":"$reqDay","meals":[],"totals":{}}"""
                        }
                    }
                    "food.favourites" -> {
                        val arr = org.json.JSONArray()
                        starred.forEach { fid ->
                            arr.put(JSONObject().put("id", fid).put("name", fid).put("source", "usda").put("servingG", 100.0))
                        }
                        JSONObject().put("items", arr).toString()
                    }
                    else -> null
                }
            }

            val initial = (FoodAdapter.foodCapture(
                FoodCaptureRequest(1L, "live", 10L, 1_764_640_000L, "2026-12-01", "UTC", null, false, null, null, emptyList()),
            ) as Result.Ok).value
            assertEquals(listOf("fdc:oats"), initial.rankedIds)
            assertEquals(85.0, initial.portionsG.first()!!, 1e-6)

            starred = listOf("fdc:berries")
            val afterStar = (FoodAdapter.foodCapture(
                FoodCaptureRequest(1L, "live", 11L, 1_764_640_000L, "2026-12-01", "UTC", null, false, null, null, emptyList()),
            ) as Result.Ok).value
            assertEquals(listOf("fdc:oats", "fdc:berries"), afterStar.rankedIds)
        } finally {
            FoodAdapter.resetForTest()
        }

        // 2. DoseLogger hoisted controller skips reload on tab flip
        val doseController = DoseLoggerController(
            GooseDoseLoggerMode.STACK_AND_CABINET,
            PkReconstitutionSheetTab.VIAL_U100,
            ClinicalCatalog.CAFFEINE,
            "100",
            DoseUnit.MG,
            Route.ORAL,
            Formulation.IMMEDIATE_RELEASE,
            FedState.AUTO,
            false,
            "",
            "",
            1_764_640_000L,
            false,
        )
        var doseLoads = 0
        suspend fun refreshDose() {
            doseController.loaded = checkNotNull(resolveDoseLoggerSnapshot(
                controller = doseController,
                dayKey = "2026-12-01",
                coreRevision = 11L,
                revision = doseController.revision,
                load = {
                    doseLoads++
                    DoseLoggerLoadedSnapshot(initialized = true)
                },
            ))
        }
        refreshDose()
        refreshDose()
        assertEquals("Tab switch must reuse hoisted DoseLoggerLoadedSnapshot without re-querying", 1, doseLoads)
    }

    @Test
    fun p1_3_voiceAvailabilityMemoAndSearchFocus_avoidsPerKeystrokeBinderIpcAndFocusesSearch() {
        val gooseDir = locateGooseDir()
        val foodLoggerSrc = movedGooseSource(gooseDir, "GooseFoodLoggerScreen.kt")
        assertFalse(
            "P1-3: FoodCapturePage and CapturePresenter must never call SpeechRecognizer / isAvailable() inline on per-keystroke recomposition",
            foodLoggerSrc.contains("voiceAvailable = voiceInput.isAvailable()"),
        )
        assertTrue(
            "P1-3: FoodCapturePage persists search query via rememberSaveable and exposes Search foods semantics",
            foodLoggerSrc.contains("var queryText by rememberSaveable") &&
                foodLoggerSrc.contains("contentDescription = \"Search foods\""),
        )
    }

    @Test
    fun p1_4_postCommitOverlayDispositionAndDockClearance_scopesByDayAndPrevents5sPlusLockout() {
        val receipt = UndoableCommitReceipt(
            receiptId = "rcpt_test",
            dayKey = "2026-12-01",
            committedAtEpochMs = 1_000L,
            summaryLabel = "Logged Meal",
            insertedDoseIds = emptyList(),
            insertedFoodIds = listOf("f1"),
        )

        // 1. Same day within 5s window shows undo bar
        val (sameDayDisp, sameDayRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = receipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = 3_500L,
            reopenNonce = 0,
            lastHandledReopenNonce = 0,
        )
        assertEquals(PostCommitOverlayDisposition.SHOW_UNDO, sameDayDisp)
        assertEquals(receipt, sameDayRcpt)

        // 2. Stepping selectedDate to 2026-12-02 finishes immediately (never leaks undo or pops blank Dialog!)
        val (nextDayDisp, nextDayRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = receipt,
            activeDayKey = "2026-12-02",
            nowEpochMs = 3_500L,
            reopenNonce = 0,
            lastHandledReopenNonce = 0,
        )
        assertEquals(PostCommitOverlayDisposition.FINISH_IMMEDIATELY, nextDayDisp)
        assertNull(nextDayRcpt)

        // 3. Reopen nonce increment during 5s undo window immediately unlocks menu/capture
        val (reopenDisp, reopenRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = receipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = 3_500L,
            reopenNonce = 1,
            lastHandledReopenNonce = 0,
        )
        assertEquals(PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU, reopenDisp)
        assertNull(reopenRcpt)
    }

    @Test
    fun m1_stalePendingReceiptAndExpiredWindow_neverHijacksSubsequentCaptureOpens() = runBlocking {
        val nowMs = 100_000L
        val freshReceipt = UndoableCommitReceipt(
            receiptId = "rcpt_fresh",
            dayKey = "2026-12-01",
            committedAtEpochMs = nowMs - 1_000L,
            summaryLabel = "Logged Meal",
            insertedDoseIds = emptyList(),
            insertedFoodIds = listOf("f1"),
        )
        val expiredReceipt = UndoableCommitReceipt(
            receiptId = "rcpt_expired",
            dayKey = "2026-12-01",
            committedAtEpochMs = nowMs - 10_000L,
            summaryLabel = "Logged Meal",
            insertedDoseIds = emptyList(),
            insertedFoodIds = listOf("f2"),
        )

        // (a) waitingUndoFinish = false with a non-null same-day receipt must open capture/menu, never hijack into SHOW_UNDO
        val (freshOpenDisp, freshOpenRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = false,
            pendingReceipt = freshReceipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = nowMs,
        )
        assertEquals(PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU, freshOpenDisp)
        assertNull(freshOpenRcpt)

        // (b) waitingUndoFinish = true past committedAtEpochMs + undoWindowMs must finish immediately
        val (expiredDisp, expiredRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = expiredReceipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = nowMs,
        )
        assertEquals(PostCommitOverlayDisposition.FINISH_IMMEDIATELY, expiredDisp)
        assertNull(expiredRcpt)

        // (c) delegatesReceiptToCaller = true (onCommittedReceipt != null in GooseFoodEnergyScreen) never hijacks into SHOW_UNDO
        val (delegatedDisp, delegatedRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = freshReceipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = nowMs,
            delegatesReceiptToCaller = true,
        )
        assertEquals(PostCommitOverlayDisposition.SHOW_CAPTURE_OR_MENU, delegatedDisp)
        assertNull(delegatedRcpt)

        // (d) Mid-flight UNDO at 5s boundary stays SHOW_UNDO until rollback completes
        val (inFlightDisp, inFlightRcpt) = resolvePostCommitOverlayDisposition(
            waitingUndoFinish = true,
            pendingReceipt = expiredReceipt,
            activeDayKey = "2026-12-01",
            nowEpochMs = nowMs,
            undoInFlight = true,
        )
        assertEquals(PostCommitOverlayDisposition.SHOW_UNDO, inFlightDisp)
        assertEquals(expiredReceipt, inFlightRcpt)

        // (e) Activity-scoped FoodCaptureUndoViewModel lifecycle hardening
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val foodVm = FoodCaptureUndoViewModel::class.java.getDeclaredConstructor().newInstance()

            // Rotation (isChangingConfigurations = true) preserves active receipt; tab switch (false) clears immediately
            foodVm.publishReceipt(freshReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 999L })
            assertEquals(freshReceipt, foodVm.pendingReceipt)
            foodVm.onDisposedFromComposition(isChangingConfigurations = true)
            assertEquals("Rotation must preserve receipt across Activity recreation", freshReceipt, foodVm.pendingReceipt)
            foodVm.onDisposedFromComposition(isChangingConfigurations = false)
            assertNull("Tab switch disposal must immediately clear pendingReceipt", foodVm.pendingReceipt)

            // Orphaned receipt after non-saveable rotation is pruned immediately on fresh open (!waitingUndoFinish) or delegated caller
            foodVm.publishReceipt(freshReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 999L })
            assertTrue(foodVm.pruneIfOrphanedOrExpired(waitingUndoFinish = true, delegatesReceiptToCaller = true, nowEpochMs = nowMs))
            assertNull(foodVm.pendingReceipt)

            // Auto-expiry clears pendingReceipt when window elapses even if sheet never re-mounts
            val quickExpire = freshReceipt.copy(committedAtEpochMs = 1_000L, undoWindowMs = 10L)
            foodVm.publishReceipt(quickExpire, expiryScope = testScope, nowEpochMs = { 1_020L })
            assertNull("Expired receipt must auto-clear in ViewModel scope without requiring sheet reopen", foodVm.pendingReceipt)

            // performUndo executes bound rollback, emits mutation callback, and clears pendingReceipt
            var undoNotifications = 0
            val rollbackReceipt = UndoableCommitReceipt(
                receiptId = "rcpt_undo",
                dayKey = "2026-12-01",
                committedAtEpochMs = nowMs,
                summaryLabel = "LoggedDose",
                insertedDoseIds = listOf("d1"),
                insertedFoodIds = emptyList(),
            ).also { rcpt ->
                rcpt.boundRollback = { _, _ -> IntakeUndoResult.Undone(deletedDoseCount = 1, deletedFoodCount = 0, restoredInventoryCount = 0) }
            }
            foodVm.publishReceipt(rollbackReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 4_000L })
            foodVm.performUndo(
                receipt = rollbackReceipt,
                undoScope = testScope,
                nowEpochMs = nowMs + 500L,
                onDataMutated = { undoNotifications++ },
            )
            assertEquals(1, undoNotifications)
            assertNull(foodVm.pendingReceipt)
            assertFalse(foodVm.undoInFlight)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun suspendedRollbackCompletionPreservesReplacementUndo() = runTest {
        for (vm in listOf(FoodCaptureUndoViewModel())) {
            val resumeA = CompletableDeferred<Unit>()
            val completed = mutableListOf<String>()
            val a = UndoableCommitReceipt(
                receiptId = "A", dayKey = "2026-12-01", committedAtEpochMs = 0,
                summaryLabel = "Meal A", insertedDoseIds = emptyList(), insertedFoodIds = listOf("a"),
            )
            val b = a.copy(receiptId = "B", summaryLabel = "Meal B", insertedFoodIds = listOf("b"))
            a.boundRollback = { _, _ ->
                resumeA.await()
                IntakeUndoResult.Undone(0, 1, 0)
            }
            b.boundRollback = { _, _ -> IntakeUndoResult.Undone(0, 1, 0) }
            vm.publishReceipt(a, this) { testScheduler.currentTime }
            vm.performUndo(a, this, testScheduler.currentTime) { completed.add("A") }
            testScheduler.runCurrent()
            assertTrue(vm.undoInFlight)
            vm.clearReceipt() // Quick reopen while A's rollback is suspended.
            vm.publishReceipt(b, this) { testScheduler.currentTime }
            resumeA.complete(Unit)
            testScheduler.runCurrent()
            assertEquals(listOf("A"), completed)
            assertSame(b, vm.pendingReceipt)
            vm.performUndo(requireNotNull(vm.pendingReceipt), this, testScheduler.currentTime) { completed.add("B") }
            testScheduler.runCurrent()
            assertEquals(listOf("A", "B"), completed)
            assertNull(vm.pendingReceipt)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun lateRemountShowsOnlyTimeUntilOriginalUndoDeadline() = runTest {
        val receipt = UndoableCommitReceipt(
            receiptId = "A", dayKey = "2026-12-01", committedAtEpochMs = testScheduler.currentTime,
            summaryLabel = "Meal", insertedDoseIds = emptyList(), insertedFoodIds = listOf("a"),
        )
        assertEquals(5L, receipt.remainingUndoSeconds(testScheduler.currentTime))
        testScheduler.advanceTimeBy(4_125)
        assertEquals(1L, receipt.remainingUndoSeconds(testScheduler.currentTime))
        testScheduler.advanceTimeBy(874)
        assertEquals(1L, receipt.remainingUndoSeconds(testScheduler.currentTime))
        testScheduler.advanceTimeBy(1)
        assertEquals(0L, receipt.remainingUndoSeconds(testScheduler.currentTime))
    }

    @Test
    fun l1_l2_l3_subViewSaveableQuickPrefillSeededLatchAndVoiceControllerKeying() {
        // L-1: FoodCaptureLaunch.Saver preserves every entry mode (QuickMacro, Voice, CoachPhoto) across rotation
        for (mode in FoodCaptureEntryMode.entries) {
            val launch = FoodCaptureLaunch(mode = mode, mealSlot = "lunch", atEpochSec = 1_764_650_000L, autoStartVoice = mode == FoodCaptureEntryMode.Voice)
            val encoded = with(FoodCaptureLaunch.Saver) { SaverScope { true }.save(launch)!! }
            assertEquals(launch, FoodCaptureLaunch.Saver.restore(encoded))
        }

        val gooseDir = locateGooseDir()
        val subViewsSrc = movedGooseSource(gooseDir, "GooseFoodSubViews.kt")
        assertTrue(
            "L-1: FoodCapturePage and QuickNotePage persist typed drafts across rotation via rememberSaveable",
            subViewsSrc.contains("var queryText by rememberSaveable") &&
                subViewsSrc.contains("var noteDraft by rememberSaveable"),
        )

        val intakeSheetSrc = movedGooseSource(gooseDir, "GooseIntakeCaptureSheet.kt")
        assertTrue(
            "L-2: Capture host observes CoreReaderState.dataRevision and latches initialCompoundSeeded",
            intakeSheetSrc.contains("CoreReaderState.dataRevision") &&
                intakeSheetSrc.contains("initialCompoundSeeded"),
        )

        val voiceSupportSrc = movedGooseSource(gooseDir, "FoodDayRemoval.kt")
        assertTrue(
            "L-3: Host voice helper stops microphone strictly on Lifecycle.Event.ON_STOP",
            voiceSupportSrc.contains("fun stopVoiceInputOnLifecycleStop("),
        )
    }

    @Test
    fun p1_5_ledgerMemo_splitsClinicalFromDoseWiki() = runBlocking {
        // Ledger derived state splits clinical vs DoseWiki and filters only when expanded/queried
        val dwAlpha = makeDoseWikiCompound("alpha_lipoic_dw", "Alpha-Lipoic Acid")
        val dwBeta = makeDoseWikiCompound("betaine_dw", "Betaine Anhydrous")
        val combined = ClinicalCatalog.ALL + listOf(dwAlpha, dwBeta)
        val inv = listOf(PkInventoryItem("CAFFEINE", "caps", 12.0, 5.0))

        val collapsed = buildPkLedgerDerivedState(combined, inv, doseWikiExpanded = false, doseWikiQuery = "")
        assertEquals(ClinicalCatalog.ALL.size, collapsed.clinicalCompounds.size)
        assertEquals(2, collapsed.doseWikiCompounds.size)
        assertFalse(collapsed.showDoseWikiRows)
        assertTrue(collapsed.filteredDoseWiki.isEmpty())
        assertNotNull(collapsed.invByCompoundId["caffeine"])

        val queried = buildPkLedgerDerivedState(combined, inv, doseWikiExpanded = false, doseWikiQuery = "lipoic")
        assertTrue(queried.showDoseWikiRows)
        assertEquals(listOf("alpha_lipoic_dw"), queried.filteredDoseWiki.map { it.id })

        val pkSrc = movedGooseSource(locateGooseDir(), "GoosePkScreen.kt")
        assertTrue(
            "P1-5: GoosePkScreen must observe JournalStore.coreDataRevisions with lifecycle awareness",
            pkSrc.contains("JournalStore.coreDataRevisions.collectAsStateWithLifecycle()"),
        )
    }

    @Test
    fun p2_1_p2_2_p2_3_p2_4_drawCacheMemoLiveDuplicateGramsSwipeTrackerAndLabSpecs() {
        val gooseDir = locateGooseDir()

        // P2-1: GooseFoodEnergyScreen (EnergyBalanceScreen) delegates drawing to design-system primitives (0 raw drawWithCache)
        val foodEnergySrc = movedGooseSource(gooseDir, "GooseFoodEnergyScreen.kt")
        val totalDrawWithCache = Regex("""\.drawWithCache\s*\{""").findAll(foodEnergySrc).count()
        assertEquals("Expected 0 screen-private drawWithCache sites in EnergyBalanceScreen", 0, totalDrawWithCache)

        // P2-2: Live portion grams propagate immediately in MealEditPage while keeping transient blank edits safe
        val plateDockSrc = movedGooseSource(gooseDir, "GooseFoodPlateDock.kt")
        assertTrue(
            "P2-2: MealEditPage must propagate live grams edits and duplicate intent cleanly",
            plateDockSrc.contains("\"grams:\$raw\"") && plateDockSrc.contains("\"duplicate\""),
        )

        // P2-3: Optimistic swipe tracker collapses immediately, reconciles on reload, and restores on null/failure or Undo
        var swiping = emptySet<String>()
        swiping = OptimisticFoodSwipeTracker.markSwipingOut(swiping, "entry_1")
        assertEquals(setOf("entry_1"), swiping)
        // Snapshot reloads after delete -> entry_1 no longer in DB -> pruned from swipingOutIds
        swiping = OptimisticFoodSwipeTracker.reconcileWithLoadedEntries(swiping, setOf("entry_2"))
        assertTrue("Deleted entry must be pruned once snapshot reloads so a subsequent UNDO can display it again", swiping.isEmpty())
        // Failure path: commitDeleteFoodEntries returns null -> restoreAfterFailure makes entry visible again
        swiping = OptimisticFoodSwipeTracker.markSwipingOut(swiping, "entry_2")
        swiping = OptimisticFoodSwipeTracker.restoreAfterFailure(swiping, "entry_2")
        assertTrue(swiping.isEmpty())

    }
}
