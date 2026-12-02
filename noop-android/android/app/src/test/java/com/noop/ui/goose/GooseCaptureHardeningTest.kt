package com.noop.ui.goose

import android.media.ExifInterface
import androidx.compose.runtime.saveable.SaverScope
import androidx.lifecycle.Lifecycle
import com.google.zxing.PlanarYUVLuminanceSource
import com.noop.biohack.DoseEvent
import com.noop.biohack.PkInventoryItem
import com.noop.biohack.StackCompound
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSourceKind
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCatalog
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreFood
import com.noop.food.FoodBarcodeAnalyzer
import com.noop.food.FoodLabelOcr
import com.noop.food.FoodVoiceIntent
import kotlinx.coroutines.CancellationException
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
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose directory"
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
                    compoundSpec = PkCompoundCatalog.TIRZEPATIDE_SC,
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
        assertEquals(120.0, restoredOats.grams, 1e-6)
        assertEquals(2, restoredOats.count)
        assertEquals(10.1, restoredOats.item?.per100g?.get("fiber_g") ?: 0.0, 1e-6)
        assertEquals("4001234567890", restoredOats.item?.barcode)

        val restoredQuick = restoredStaging.items[1] as StagedIntakeItem.Food
        assertEquals(160.0, restoredQuick.quickKcal ?: 0.0, 1e-6)
        assertEquals(32.0, restoredQuick.quickProteinG ?: 0.0, 1e-6)

        val restoredTirz = restoredStaging.items[2] as StagedIntakeItem.Dose
        assertEquals(PkCompoundCatalog.TIRZEPATIDE_SC.id, restoredTirz.compoundSpec.id)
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

        // FoodLoggerController & DoseLoggerController round-trip
        val foodCtrl = FoodLoggerController(FoodCaptureSubView.LabelOcr, "dinner", 1_764_660_000L, true).apply {
            query = "greek yogurt"
            activeTab = FoodFastTab.FAVORITES
            saveMealExpanded = true
            saveMealName = "Evening Bowl"
            selectedPlateKey = "food:plate:fdc:oats:search"
        }
        val restoredFoodCtrl = FoodLoggerController.decodeState(FoodLoggerController.encodeState(foodCtrl), 0L, false)
        assertEquals(FoodCaptureSubView.LabelOcr, restoredFoodCtrl.subView)
        assertEquals("dinner", restoredFoodCtrl.mealSlot)
        assertEquals("greek yogurt", restoredFoodCtrl.query)
        assertEquals(FoodFastTab.FAVORITES, restoredFoodCtrl.activeTab)
        assertEquals("Evening Bowl", restoredFoodCtrl.saveMealName)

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
            PkCompoundCatalog.CAFFEINE,
            0L,
        )
        assertEquals(GooseDoseLoggerMode.SUPPLY_AND_VIAL, restoredDoseCtrl.mode)
        assertEquals(PkReconstitutionSheetTab.SUPPLY, restoredDoseCtrl.supplyTab)
        assertEquals("citicoline_dw", restoredDoseCtrl.selectedSpec.id)
        assertEquals("500", restoredDoseCtrl.amountText)
        assertEquals("citi", restoredDoseCtrl.searchQuery)
        assertEquals(setOf("stack:1"), restoredDoseCtrl.uncheckedStackItemKeys)
        assertTrue(restoredDoseCtrl.memorySeeded)

        // PkSheetRequest + FoodCaptureLaunchRequest + FoodEnergyOverlayPersistence savers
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
        val launchReq = FoodCaptureLaunchRequest(mealSlot = "lunch", atEpochSec = 1_764_655_000L)
        val savedLaunch = with(FoodCaptureLaunchRequest.Saver) { SaverScope { true }.save(launchReq)!! }
        assertEquals(launchReq, FoodCaptureLaunchRequest.Saver.restore(savedLaunch))
    }

    @Test
    fun p1_1_imeInsetAndPlateCompactness_eliminatesNestedImePaddingAndBoundsInspectors() {
        assertFalse(shouldCollapsePlateMetersForIme(imeVisible = false))
        assertTrue(shouldCollapsePlateMetersForIme(imeVisible = true))

        val gooseDir = locateGooseDir()
        val subViewsSrc = File(gooseDir, "GooseFoodSubViews.kt").readText(Charsets.UTF_8)
        assertFalse(
            "P1-1: GooseFoodSubViews must not nest duplicate .imePadding() inside GooseFoodLoggerScreen",
            subViewsSrc.contains(".imePadding()"),
        )

        val foodLoggerSrc = File(gooseDir, "GooseFoodLoggerScreen.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-1: GooseFoodLoggerScreen must gate statusBars/navigationBars/imePadding behind showTopChrome",
            Regex("""if\s*\(\s*showTopChrome\s*\)\s*\{\s*Modifier\.statusBarsPadding\(\)\.navigationBarsPadding\(\)\.imePadding\(\)""").containsMatchIn(foodLoggerSrc),
        )
        assertTrue(
            "P1-1: GooseFoodLoggerScreen must bound inspectedPlateFood height and scroll when IME is open",
            foodLoggerSrc.contains("Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())"),
        )

        val doseLoggerSrc = File(gooseDir, "GooseDoseLoggerScreen.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-1: GooseDoseLoggerScreen must gate statusBars/navigationBars/imePadding behind showTopChrome",
            Regex("""if\s*\(\s*showTopChrome\s*\)\s*\{\s*Modifier\.statusBarsPadding\(\)\.navigationBarsPadding\(\)\.imePadding\(\)""").containsMatchIn(doseLoggerSrc),
        )

        val intakeSheetSrc = File(gooseDir, "GooseIntakeCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-1: IntakeStagedDoseInspector must bound heightIn(max = 200.dp) with verticalScroll",
            intakeSheetSrc.contains(".heightIn(max = 200.dp)") && intakeSheetSrc.contains(".verticalScroll(rememberScrollState())"),
        )
    }

    @Test
    fun p1_2_stickyScannerNonceAndSnapshotSplit_consumesNonceOnceAndSkips14DayJniOnTabFlipOrStar() = runBlocking {
        // 1. Sticky scanner nonce resets immediately on consumption so tab flips never re-hijack into Barcode
        var openScannerNonce = 1
        var subView = FoodCaptureSubView.Main
        val firstTriggered = consumeScannerNonceIfPending(
            nonce = openScannerNonce,
            onOpenBarcode = { subView = FoodCaptureSubView.Barcode },
            onConsumed = { openScannerNonce = 0 },
        )
        assertTrue(firstTriggered)
        assertEquals(FoodCaptureSubView.Barcode, subView)
        assertEquals(0, openScannerNonce)

        // User navigates back to Main, flips DOSE & STACK -> FOOD & DRINK: nonce is 0 so Main stays active!
        subView = FoodCaptureSubView.Main
        val secondTriggered = consumeScannerNonceIfPending(
            nonce = openScannerNonce,
            onOpenBarcode = { subView = FoodCaptureSubView.Barcode },
            onConsumed = { openScannerNonce = 0 },
        )
        assertFalse(secondTriggered)
        assertEquals(FoodCaptureSubView.Main, subView)

        // 2. FoodLogger snapshot split: 0 dayBase calls on tab flip or favorite star toggle!
        val oats = makeFoodItem("fdc:oats", "usda", "Rolled Oats")
        val berries = makeFoodItem("fdc:berries", "usda", "Blueberries")
        val controller = FoodLoggerController(FoodCaptureSubView.Main, null, 1_764_640_000L, false)
        var dayBaseLoads = 0
        var catalogLoads = 0
        var starred = emptyList<CoreFood.Item>()

        suspend fun refreshFood(dayKey: String, coreRev: Long) {
            controller.loaded = resolveFoodLoggerSnapshot(
                controller = controller,
                dayKey = dayKey,
                coreRevision = coreRev,
                listRevision = controller.listRevision,
                loadDayBase = {
                    dayBaseLoads++
                    FoodLoggerDayBaseCache(
                        dayKey = dayKey,
                        coreRevision = coreRev,
                        prepared = true,
                        history14d = listOf(
                            CoreFood.Entry("e1", 100L, "2026-11-30", "breakfast", "fdc:oats", "Rolled Oats", null, 85.0, null, mapOf("energy_kcal" to 212.0), oats.per100g, "search", null),
                        ),
                        eatenKcal = 640.0,
                        targetKcal = 2_300.0,
                    )
                },
                loadCatalog = {
                    catalogLoads++
                    FoodLoggerCatalogBundle(
                        recents = listOf(oats to 85.0),
                        favourites = starred,
                        ownAll = emptyList(),
                    )
                },
            )
        }

        // Initial open -> 1 dayBase load + 1 catalog load
        refreshFood("2026-12-01", coreRev = 10L)
        assertEquals(1, dayBaseLoads)
        assertEquals(1, catalogLoads)
        assertTrue(controller.loaded.favourites.isEmpty())

        // Tab flip back to FOOD & DRINK with hoisted controller -> 0 dayBase loads, 0 catalog loads!
        refreshFood("2026-12-01", coreRev = 10L)
        assertEquals(1, dayBaseLoads)
        assertEquals(1, catalogLoads)

        // Star toggle (listRevision++) -> 0 dayBase loads (skips 15 CoreFood.day + EnergyPlan JNI!), 1 fast catalog load!
        starred = listOf(berries)
        controller.listRevision++
        refreshFood("2026-12-01", coreRev = 10L)
        assertEquals("Starring a food must never re-run 14-day CoreFood.day / EnergyPlan base queries", 1, dayBaseLoads)
        assertEquals(2, catalogLoads)
        assertEquals(listOf("fdc:berries"), controller.loaded.favourites.map { it.id })
        assertEquals("fdc:oats", controller.loaded.frequent.first().item.id)

        // Core revision bump (e.g. meal logged) -> refreshes dayBase
        refreshFood("2026-12-01", coreRev = 11L)
        assertEquals(2, dayBaseLoads)
        assertEquals(3, catalogLoads)

        // 3. DoseLogger hoisted controller skips reload on tab flip
        val doseController = DoseLoggerController(
            GooseDoseLoggerMode.STACK_AND_CABINET,
            PkReconstitutionSheetTab.VIAL_U100,
            PkCompoundCatalog.CAFFEINE,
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
            doseController.loaded = resolveDoseLoggerSnapshot(
                controller = doseController,
                dayKey = "2026-12-01",
                coreRevision = 11L,
                revision = doseController.revision,
                load = {
                    doseLoads++
                    DoseLoggerLoadedSnapshot(initialized = true)
                },
            )
        }
        refreshDose()
        refreshDose()
        assertEquals("Tab switch must reuse hoisted DoseLoggerLoadedSnapshot without re-querying", 1, doseLoads)
    }

    @Test
    fun p1_3_voiceAvailabilityMemoAndSearchFocus_avoidsPerKeystrokeBinderIpcAndFocusesSearch() {
        val gooseDir = locateGooseDir()
        val foodLoggerSrc = File(gooseDir, "GooseFoodLoggerScreen.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-3: voiceInput.isAvailable() must be memoized via remember(voiceInput)",
            foodLoggerSrc.contains("val voiceAvailable = remember(voiceInput) { voiceInput.isAvailable() }"),
        )
        assertFalse(
            "P1-3: FoodLoggerMainColumn must not call voiceInput.isAvailable() inline on recomposition",
            foodLoggerSrc.contains("voiceAvailable = voiceInput.isAvailable()"),
        )
        assertTrue(
            "P1-3: Bottom-rail SEARCH pill must request focus on search OutlinedTextField",
            foodLoggerSrc.contains("searchFocusRequester.requestFocus()") &&
                foodLoggerSrc.contains("keyboardController?.show()") &&
                foodLoggerSrc.contains(".focusRequester(focusRequester)"),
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

        // 4. Both tab-level undo overlays clear GooseFloatingPillDock (bottom = 88.dp)
        val gooseDir = locateGooseDir()
        val actionSrc = File(gooseDir, "GooseActionFlows.kt").readText(Charsets.UTF_8)
        val foodSheetSrc = File(gooseDir, "GooseFoodCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue("GooseActionUndoOverlay must clear floating dock with bottom = 88.dp", actionSrc.contains("bottom = 88.dp"))
        assertTrue("FoodCaptureUndoOverlay must clear floating dock with bottom = 88.dp", foodSheetSrc.contains("bottom = 88.dp"))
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

        // (e) Activity-scoped FoodCaptureUndoViewModel & ActionSheetUndoViewModel lifecycle hardening
        val testScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val foodVm = FoodCaptureUndoViewModel::class.java.getDeclaredConstructor().newInstance()
            val actionVm = ActionSheetUndoViewModel::class.java.getDeclaredConstructor().newInstance()

            // Rotation (isChangingConfigurations = true) preserves active receipt; tab switch (false) clears immediately
            foodVm.publishReceipt(freshReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 999L })
            assertEquals(freshReceipt, foodVm.pendingReceipt)
            foodVm.onDisposedFromComposition(isChangingConfigurations = true)
            assertEquals("Rotation must preserve receipt across Activity recreation", freshReceipt, foodVm.pendingReceipt)
            foodVm.onDisposedFromComposition(isChangingConfigurations = false)
            assertNull("Tab switch disposal must immediately clear pendingReceipt", foodVm.pendingReceipt)

            // Orphaned receipt after non-saveable rotation is pruned immediately on fresh open (!waitingUndoFinish) or delegated caller
            actionVm.publishReceipt(freshReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 999L })
            assertTrue(actionVm.pruneIfOrphanedOrExpired(waitingUndoFinish = false, nowEpochMs = nowMs))
            assertNull(actionVm.pendingReceipt)

            foodVm.publishReceipt(freshReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 999L })
            assertTrue(foodVm.pruneIfOrphanedOrExpired(waitingUndoFinish = true, delegatesReceiptToCaller = true, nowEpochMs = nowMs))
            assertNull(foodVm.pendingReceipt)

            // Auto-expiry clears pendingReceipt when window elapses even if sheet never re-mounts
            val quickExpire = freshReceipt.copy(committedAtEpochMs = 1_000L, undoWindowMs = 10L)
            actionVm.publishReceipt(quickExpire, expiryScope = testScope, nowEpochMs = { 1_020L })
            assertNull("Expired receipt must auto-clear in ViewModel scope without requiring sheet reopen", actionVm.pendingReceipt)

            // performUndo executes bound rollback, emits mutation callback, and clears pendingReceipt
            var undoNotifications = 0
            val rollbackReceipt = UndoableCommitReceipt(
                receiptId = "rcpt_undo",
                dayKey = "2026-12-01",
                committedAtEpochMs = nowMs,
                summaryLabel = "Logged Dose",
                insertedDoseIds = listOf("d1"),
                insertedFoodIds = emptyList(),
            ).also { rcpt ->
                rcpt.boundRollback = { _, _ -> IntakeUndoResult.Undone(deletedDoseCount = 1, deletedFoodCount = 0, restoredInventoryCount = 0) }
            }
            actionVm.publishReceipt(rollbackReceipt, expiryScope = testScope, nowEpochMs = { nowMs - 4_000L })
            actionVm.performUndo(
                receipt = rollbackReceipt,
                undoScope = testScope,
                nowEpochMs = nowMs + 500L,
                onDataMutated = { undoNotifications++ },
            )
            assertEquals(1, undoNotifications)
            assertNull(actionVm.pendingReceipt)
            assertFalse(actionVm.undoInFlight)
        } finally {
            testScope.cancel()
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun suspendedRollbackCompletionPreservesReplacementUndo() = runTest {
        for (vm in listOf(FoodCaptureUndoViewModel(), ActionSheetUndoViewModel())) {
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
        // L-1: FoodLoggerController preserves quickPrefill across rotation so voice-seeded QuickMacro keeps origin & prefillKey
        val ctrlWithPrefill = FoodLoggerController(FoodCaptureSubView.QuickMacro, "lunch", 1_764_650_000L, false).apply {
            quickPrefill = FoodVoiceIntent.QuickMacroIntent(
                name = "Protein Smoothie",
                kcal = 420.0,
                proteinG = 38.0,
                carbsG = 44.0,
                fatG = 9.5,
            )
            voiceQueryActive = true
        }
        val restoredCtrl = FoodLoggerController.decodeState(FoodLoggerController.encodeState(ctrlWithPrefill), 0L, false)
        assertEquals(ctrlWithPrefill.quickPrefill, restoredCtrl.quickPrefill)

        // L-1: FoodLabelOcrDraft and FoodQuickMacroDraft savers round-trip typed sub-form fields across rotation
        val ocrDraft = FoodLabelOcrDraft(
            initialName = "Skyr 0%",
            initialBrand = "Nordic Dairy",
            initialServingText = "170",
            initialValues = mapOf("energy_kcal" to "63", "protein_g" to "11", "carbs_g" to "4", "fat_g" to "0.2"),
        )
        val savedOcr = with(FoodLabelOcrDraft.Saver) { SaverScope { true }.save(ocrDraft)!! }
        val restoredOcr = FoodLabelOcrDraft.Saver.restore(savedOcr)!!
        assertEquals("Skyr 0%", restoredOcr.name)
        assertEquals("Nordic Dairy", restoredOcr.brand)
        assertEquals("170", restoredOcr.servingText)
        assertEquals("11", restoredOcr.values["protein_g"])

        val quickDraft = FoodQuickMacroDraft.fromPrefill(ctrlWithPrefill.quickPrefill).apply {
            kcalText = "455"
        }
        val savedQuick = with(FoodQuickMacroDraft.Saver) { SaverScope { true }.save(quickDraft)!! }
        val restoredQuick = FoodQuickMacroDraft.Saver.restore(savedQuick)!!
        assertEquals("Protein Smoothie", restoredQuick.name)
        assertEquals("455", restoredQuick.kcalText)
        assertEquals("38", restoredQuick.proteinText)

        // L-2: seedInitialCompoundOnce stages initialCompoundId once, and never re-stages after user unstages & rotates
        val (seededFirst, stagedInitial) = seedInitialCompoundOnce(
            alreadySeeded = false,
            stagingState = IntakeStagingState.Empty,
            preSpec = PkCompoundCatalog.CAFFEINE,
            lastDoseMemory = emptyMap(),
            savedPresets = emptyList(),
            takenAtEpochSec = 1_764_640_000L,
        )
        assertTrue(seededFirst)
        assertEquals(1, stagedInitial.stagedItems.size)
        val unstaged = IntakeStagingReducer.removeItem(stagedInitial, "dose:initial:${PkCompoundCatalog.CAFFEINE.id}")
        assertEquals(IntakeStagingState.Empty, unstaged)
        val (seededAfterRotate, afterRotateState) = seedInitialCompoundOnce(
            alreadySeeded = seededFirst,
            stagingState = unstaged,
            preSpec = PkCompoundCatalog.CAFFEINE,
            lastDoseMemory = emptyMap(),
            savedPresets = emptyList(),
            takenAtEpochSec = 1_764_640_000L,
        )
        assertTrue(seededAfterRotate)
        assertEquals("Unstaged initialCompoundId must stay Empty across rotation or coreRevision refresh", IntakeStagingState.Empty, afterRotateState)

        val gooseDir = locateGooseDir()
        val subViewsSrc = File(gooseDir, "GooseFoodSubViews.kt").readText(Charsets.UTF_8)
        assertTrue(
            "L-1: FoodLabelOcrSubView, FoodQuickMacroSubView, and FoodCoachPhotoSubView must persist form drafts via rememberSaveable",
            subViewsSrc.contains("rememberSaveable(saver = FoodLabelOcrDraft.Saver)") &&
                subViewsSrc.contains("rememberSaveable(prefillKey, saver = FoodQuickMacroDraft.Saver)") &&
                subViewsSrc.contains("var description by rememberSaveable"),
        )

        val intakeSheetSrc = File(gooseDir, "GooseIntakeCaptureSheet.kt").readText(Charsets.UTF_8)
        assertTrue(
            "L-2: GooseIntakeCaptureSheet must observe CoreReaderState.dataRevision for savedPresets and latch initialCompoundSeeded",
            intakeSheetSrc.contains("CoreReaderState.dataRevision.collectAsStateWithLifecycle()") &&
                intakeSheetSrc.contains("initialCompoundSeeded"),
        )

        val foodLoggerSrc = File(gooseDir, "GooseFoodLoggerScreen.kt").readText(Charsets.UTF_8)
        assertTrue(
            "L-3: voiceInput and lifecycle DisposableEffect must key on controller so date switches never hold a stale controller",
            foodLoggerSrc.contains("val voiceInput = remember(context, controller)") &&
                foodLoggerSrc.contains("DisposableEffect(lifecycleOwner, voiceInput, controller)"),
        )
    }

    @Test
    fun p1_5_pkStoreMutationAndLedgerMemo_bumpsCoreReaderStateAndMemoizes443CompoundSplit() = runBlocking {
        var coreNotifications = 0
        var refreshBumps = 0

        // Successful store mutation bumps both CoreReaderState and local refreshTick
        executePkStoreMutation(
            mutateOffMain = { },
            notifyCoreDataChanged = { coreNotifications++ },
            bumpRefreshTick = { refreshBumps++ },
        )
        assertEquals(1, coreNotifications)
        assertEquals(1, refreshBumps)

        // Failed store mutation does not emit false CoreReaderState bump
        executePkStoreMutation(
            mutateOffMain = { throw IllegalStateException("simulated db error") },
            notifyCoreDataChanged = { coreNotifications++ },
            bumpRefreshTick = { refreshBumps++ },
        )
        assertEquals(1, coreNotifications)
        assertEquals(2, refreshBumps)

        // CancellationException propagates cleanly
        var cancelled = false
        try {
            executePkStoreMutation(
                mutateOffMain = { throw CancellationException("cancelled") },
                notifyCoreDataChanged = { coreNotifications++ },
                bumpRefreshTick = { refreshBumps++ },
            )
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)

        // Ledger derived state splits clinical vs DoseWiki and filters only when expanded/queried
        val dwAlpha = makeDoseWikiCompound("alpha_lipoic_dw", "Alpha-Lipoic Acid")
        val dwBeta = makeDoseWikiCompound("betaine_dw", "Betaine Anhydrous")
        val combined = PkCompoundCatalog.ALL + listOf(dwAlpha, dwBeta)
        val inv = listOf(PkInventoryItem("CAFFEINE", "caps", 12.0, 5.0))

        val collapsed = buildPkLedgerDerivedState(combined, inv, doseWikiExpanded = false, doseWikiQuery = "")
        assertEquals(PkCompoundCatalog.ALL.size, collapsed.clinicalCompounds.size)
        assertEquals(2, collapsed.doseWikiCompounds.size)
        assertFalse(collapsed.showDoseWikiRows)
        assertTrue(collapsed.filteredDoseWiki.isEmpty())
        assertNotNull(collapsed.invByCompoundId["caffeine"])

        val queried = buildPkLedgerDerivedState(combined, inv, doseWikiExpanded = false, doseWikiQuery = "lipoic")
        assertTrue(queried.showDoseWikiRows)
        assertEquals(listOf("alpha_lipoic_dw"), queried.filteredDoseWiki.map { it.id })

        val pkSrc = File(locateGooseDir(), "GoosePkScreen.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P1-5: GoosePkScreen must observe CoreReaderState.dataRevision with lifecycle awareness",
            pkSrc.contains("val coreRevision by CoreReaderState.dataRevision.collectAsStateWithLifecycle()"),
        )
    }

    @Test
    fun p2_1_p2_2_p2_3_p2_4_drawCacheMemoLiveDuplicateGramsSwipeTrackerAndLabSpecs() {
        val gooseDir = locateGooseDir()

        // P2-1: Every drawWithCache in GooseFoodEnergyScreen is wrapped inside remember(...)
        val foodEnergySrc = File(gooseDir, "GooseFoodEnergyScreen.kt").readText(Charsets.UTF_8)
        val totalDrawWithCache = Regex("""\.drawWithCache\s*\{""").findAll(foodEnergySrc).count()
        val rememberedDrawWithCache = Regex("""remember\s*\([^\n]+\)\s*\{\s*Modifier(?:\s*\.[A-Za-z0-9_]+\([^\n]*\))*\s*\.drawWithCache\s*\{""").findAll(foodEnergySrc).count()
        assertEquals("Expected 5 drawWithCache sites in GooseFoodEnergyScreen", 5, totalDrawWithCache)
        assertEquals("All 5 drawWithCache sites in GooseFoodEnergyScreen must be wrapped in remember(...)", totalDrawWithCache, rememberedDrawWithCache)

        // P2-2: Live portion grams propagate immediately for Duplicate while keeping transient blank edits safe
        assertEquals(150.0, resolveLivePortionGrams("150", fallbackGrams = 100.0), 1e-6)
        assertEquals(12.5, resolveLivePortionGrams("12,5", fallbackGrams = 100.0), 1e-6)
        assertEquals(100.0, resolveLivePortionGrams("", fallbackGrams = 100.0), 1e-6)
        val plateDockSrc = File(gooseDir, "GooseFoodPlateDock.kt").readText(Charsets.UTF_8)
        assertTrue(
            "P2-2: GooseLoggedFoodEditor must update gramsValue live via onGramsChanged",
            plateDockSrc.contains("onGramsChanged = { nextG, nextLbl ->"),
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

        // P2-4: Lab stack compound lookup includes full DoseWiki catalog and hoists outside displayStack.forEach
        val doseWikiSpec = makeDoseWikiCompound("rhodiola_rosea_dw", "Rhodiola Rosea")
        val allLabSpecs = resolveAllLabCompoundSpecs(
            catalogSpecs = PkCompoundCatalog.ALL + doseWikiSpec,
            customCompounds = listOf(doseWikiSpec),
        )
        assertEquals(PkCompoundCatalog.ALL.size + 1, allLabSpecs.size)
        val resolvedStackSpec = PkStackBundleResolver.resolveSpecForStackCompound(
            StackCompound("rhodiola_rosea_dw", "Rhodiola Rosea", 250.0, 4.0, "Morning"),
            allLabSpecs,
        )
        assertEquals("rhodiola_rosea_dw", resolvedStackSpec.id)
        val labSrc = File(gooseDir, "GooseLabScreen.kt").readText(Charsets.UTF_8)
        assertFalse(
            "P2-4: GooseLabScreen must not recompute allLabSpecs inside displayStack.forEach or omit PkCatalogRegistry",
            Regex("""displayStack\.forEach\s*\{[\s\S]{0,200}val\s+allLabSpecs""").containsMatchIn(labSrc),
        )
        assertTrue(labSrc.contains("PkCatalogRegistry.loadAll(context)"))
    }
}
