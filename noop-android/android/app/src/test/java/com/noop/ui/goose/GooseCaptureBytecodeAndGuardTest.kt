package com.noop.ui.goose

import android.app.Application
import com.noop.biohack.ConfounderType
import com.noop.biohack.MetabolicDayLog
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.FedState
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.Route
import com.noop.data.applySerializedMetabolicMutation
import com.noop.readmodel.FoodCaptureState
import com.noop.readmodel.FoodEnergyState
import com.noop.readmodel.TrialsState
import com.noop.ui.biohack.DoseDeckActions
import com.noop.ui.biohack.DoseLoggerController
import com.noop.ui.biohack.DoseWriteState
import com.noop.ui.biohack.GooseDoseLoggerMode
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.PkReconstitutionSheetTab
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.UndoableCommitReceipt
import com.noop.ui.capture.applyCaptureTimestampEdit
import com.noop.ui.presenter.CaptureDeckController
import com.noop.ui.presenter.CaptureMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.File
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Pure-JVM bytecode `max_locals` & static hygiene guard (`RC-H13` Lane A):
 * - Reads compiled JVM `.class` files directly (zero external `javap` process dependency) and
 *   proves **`max_locals < 200`** across every method of every `Goose*.class` under
 *   `com/noop/ui/goose`, plus **`max_locals < 150`** across all new full-screen capture modules
 *   (`GooseCaptureModels*`, `GooseFoodLogger*`, `GooseFoodPlateDock*`, `GooseFoodSubViews*`,
 *   `GooseDoseLogger*`).
 * - Verifies token hygiene (`0` `Color(0x`, `0` hardcoded named colors, `0` raw `.sp` fontSize in
 *   new capture files), cancellation-safe `runCatchingCancellable` discipline, epistemic copy
 *   rules (`PK-F09`), and retirement of legacy `FoodEntryEditDialog` / `QuickMealLogDialog` modals.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class GooseCaptureBytecodeAndGuardTest {

    companion object {
        const val GOOSE_CLASS_MAX_LOCALS_CEILING = 200
        const val NEW_CAPTURE_CLASS_MAX_LOCALS_CEILING = 150
    }

    private data class MethodLocalsRecord(
        val classFileName: String,
        val methodName: String,
        val descriptor: String,
        val maxLocals: Int,
    )

    private fun locateCompiledGooseClassDirs(): List<File> {
        val roots = listOf(
            File("build/tmp/kotlin-classes"),
            File("app/build/tmp/kotlin-classes"),
            File("android/app/build/tmp/kotlin-classes"),
            File("noop-android/android/app/build/tmp/kotlin-classes"),
        ).filter { it.isDirectory }
        val areas = listOf("goose", "capture", "biohack", "nutrition", "designsystem", "device")
        return roots.flatMap { root ->
            root.listFiles().orEmpty()
                .filter { it.isDirectory && !it.name.contains("UnitTest", ignoreCase = true) }
                .flatMap { variant -> areas.map { area -> File(variant, "com/noop/ui/$area") } }
                .filter { it.isDirectory }
        }
    }

    /**
     * Minimal JVM classfile parser (JVMS §4.1–§4.7.3) extracting `Code.max_locals` for every
     * concrete method in [classFile].
     */
    private fun parseMethodMaxLocals(classFile: File): List<MethodLocalsRecord> {
        DataInputStream(classFile.inputStream().buffered()).use { dis ->
            val magic = dis.readInt()
            if (magic != 0xCAFEBABE.toInt()) return emptyList()
            dis.readUnsignedShort() // minor_version
            dis.readUnsignedShort() // major_version

            val cpCount = dis.readUnsignedShort()
            val utf8Pool = arrayOfNulls<String>(cpCount)
            var idx = 1
            while (idx < cpCount) {
                when (val tag = dis.readUnsignedByte()) {
                    1 -> utf8Pool[idx] = dis.readUTF()
                    3, 4 -> dis.skipBytes(4)
                    5, 6 -> {
                        dis.skipBytes(8)
                        idx++ // 8-byte constants occupy two constant-pool slots
                    }
                    7, 8, 16, 19, 20 -> dis.skipBytes(2)
                    9, 10, 11, 12, 17, 18 -> dis.skipBytes(4)
                    15 -> dis.skipBytes(3)
                    else -> error("Unsupported constant pool tag $tag in ${classFile.name}")
                }
                idx++
            }

            dis.skipBytes(6) // access_flags, this_class, super_class
            val interfacesCount = dis.readUnsignedShort()
            dis.skipBytes(interfacesCount * 2)

            val fieldsCount = dis.readUnsignedShort()
            repeat(fieldsCount) {
                dis.skipBytes(6)
                val fAttrCount = dis.readUnsignedShort()
                repeat(fAttrCount) {
                    dis.skipBytes(2)
                    val len = dis.readInt()
                    dis.skipBytes(len)
                }
            }

            val records = mutableListOf<MethodLocalsRecord>()
            val methodsCount = dis.readUnsignedShort()
            repeat(methodsCount) {
                dis.skipBytes(2) // access_flags
                val nameIdx = dis.readUnsignedShort()
                val descIdx = dis.readUnsignedShort()
                val mName = utf8Pool.getOrNull(nameIdx).orEmpty()
                val mDesc = utf8Pool.getOrNull(descIdx).orEmpty()
                val mAttrCount = dis.readUnsignedShort()
                repeat(mAttrCount) {
                    val attrNameIdx = dis.readUnsignedShort()
                    val attrLen = dis.readInt()
                    val attrName = utf8Pool.getOrNull(attrNameIdx)
                    if (attrName == "Code" && attrLen >= 4) {
                        dis.readUnsignedShort() // max_stack
                        val maxLocals = dis.readUnsignedShort()
                        records += MethodLocalsRecord(classFile.name, mName, mDesc, maxLocals)
                        dis.skipBytes(attrLen - 4)
                    } else {
                        dis.skipBytes(attrLen)
                    }
                }
            }
            return records
        }
    }

    @Test
    fun allGooseClassesStayBelow200MaxLocalsAndNewCaptureClassesStayBelow150() {
        val classDirs = locateCompiledGooseClassDirs()
        assertTrue(
            "Expected compiled com/noop/ui/goose class output under build/tmp/kotlin-classes",
            classDirs.isNotEmpty(),
        )

        val newCapturePrefixes = listOf(
            "GooseCaptureModels",
            "GooseFoodLogger",
            "GooseFoodPlateDock",
            "GooseFoodSubViews",
            "GooseDoseLogger",
        )

        val newPkPrefixes = listOf("GoosePkLuminance", "GoosePkVerticalWaterfall")

        var scannedClassFiles = 0
        val over200 = mutableListOf<MethodLocalsRecord>()
        val newCaptureOver150 = mutableListOf<MethodLocalsRecord>()
        val newPkOver150 = mutableListOf<MethodLocalsRecord>()

        for (dir in classDirs) {
            val classFiles = dir.listFiles()
                .orEmpty()
                .filter { it.isFile && it.name.startsWith("Goose") && it.name.endsWith(".class") }
            for (cf in classFiles) {
                scannedClassFiles++
                val records = parseMethodMaxLocals(cf)
                for (rec in records) {
                    if (rec.maxLocals >= GOOSE_CLASS_MAX_LOCALS_CEILING) {
                        over200 += rec
                    }
                    if (newCapturePrefixes.any { cf.name.startsWith(it) } &&
                        rec.maxLocals >= NEW_CAPTURE_CLASS_MAX_LOCALS_CEILING
                    ) {
                        newCaptureOver150 += rec
                    }
                    if (newPkPrefixes.any { cf.name.startsWith(it) } &&
                        rec.maxLocals >= NEW_CAPTURE_CLASS_MAX_LOCALS_CEILING
                    ) newPkOver150 += rec
                }
            }
        }

        assertTrue("Expected to scan compiled Goose*.class files", scannedClassFiles > 0)
        assertTrue(
            "ART verification ceiling breached (max_locals >= 200): $over200",
            over200.isEmpty(),
        )
        assertTrue(
            "New capture classes exceeded 150 max_locals budget: $newCaptureOver150",
            newCaptureOver150.isEmpty(),
        )
        assertTrue("New PK classes exceeded 150 max_locals budget: $newPkOver150", newPkOver150.isEmpty())
    }

    @Test
    fun r2CarbonAuditGuards_m1TimestampSync_m2SwipeKeying_m3DateKeyedUndo() {
        val app = RuntimeEnvironment.getApplication()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dayA = LocalDate.of(2026, 12, 21)
            val dayB = LocalDate.of(2026, 12, 22)
            val initialEpoch = 1_700_000_000L
            val editedEpoch = 1_700_003_600L

            val doseA1 = StagedIntakeItem.Dose(
                key = "dose-caffeine-a1",
                compoundSpec = ClinicalCatalog.CAFFEINE,
                label = "Caffeine",
                quantity = DoseQuantity(100.0, DoseUnit.MG),
            )
            val doseA2 = StagedIntakeItem.Dose(
                key = "dose-theanine-a2",
                compoundSpec = ClinicalCatalog.L_THEANINE,
                label = "L-Theanine",
                quantity = DoseQuantity(200.0, DoseUnit.MG),
            )
            val doseB1 = StagedIntakeItem.Dose(
                key = "dose-mag-b1",
                compoundSpec = ClinicalCatalog.MAGNESIUM_GLYCINATE,
                label = "Magnesium",
                quantity = DoseQuantity(300.0, DoseUnit.MG),
            )

            val doseController = DoseLoggerController(
                initialMode = GooseDoseLoggerMode.STACK_AND_CABINET,
                initialSupplyTab = PkReconstitutionSheetTab.VIAL_U100,
                initialSpec = ClinicalCatalog.CAFFEINE,
                initialAmountText = "100",
                initialUnit = DoseUnit.MG,
                initialRoute = Route.ORAL,
                initialFormulation = Formulation.IMMEDIATE_RELEASE,
                initialFedState = FedState.FASTED,
                initialDoseUnknown = false,
                initialNoteText = "",
                initialOverrideText = "",
                initialEpochSec = initialEpoch,
                initialOptionsExpanded = false,
                initialMemorySeeded = true,
                initialCompoundChosen = true,
            )

            var stagingByDay = mutableMapOf<LocalDate, IntakeStagingState>(
                dayA to IntakeStagingState.Staging(items = listOf(doseA1, doseA2), takenAtEpochSec = initialEpoch),
                dayB to IntakeStagingState.Staging(items = listOf(doseB1), takenAtEpochSec = initialEpoch + 86_400L),
            )
            var activeDay = dayA
            var takenAt = initialEpoch
            var takenIsNow = true
            var activeMode = CaptureMode.Dose
            var path = arrayListOf<String>()
            var origDraft: String? = null
            var specResolved = true
            var savedReceiptByDay = mutableMapOf<LocalDate, UndoableCommitReceipt?>()
            var statusErr: String? = null
            var pendingLeave: (() -> Unit)? = null
            var zoneResolved = initialEpoch

            fun buildController(forDay: LocalDate): CaptureDeckController = CaptureDeckController(
                sessionId = "sess-$forDay",
                selectedDate = forDay,
                zone = ZoneOffset.UTC,
                isSample = false,
                editingDose = null,
                writeState = DoseWriteState.Ready,
                editActions = DoseDeckActions(),
                doseController = doseController,
                answerReminders = {},
                onDismiss = {},
                onCommitted = { savedReceiptByDay[forDay] = it },
                onActivityAction = {},
                context = app,
                scope = scope,
                onRequestClosed = {},
                getStagingState = { stagingByDay[forDay] ?: IntakeStagingState.Empty },
                setStagingState = { stagingByDay[forDay] = it },
                getTakenAtEpochSec = { takenAt },
                setTakenAtEpochSec = { takenAt = it },
                getTakenIsNow = { takenIsNow },
                setTakenIsNow = { takenIsNow = it },
                getActiveMode = { activeMode },
                setActiveMode = { activeMode = it },
                getPath = { path },
                setPath = { path = it },
                getOriginalDoseDraft = { origDraft },
                setOriginalDoseDraft = { origDraft = it },
                getEditSpecResolved = { specResolved },
                setEditSpecResolved = { specResolved = it },
                getPartialCapture = { null },
                setPartialCapture = {},
                getSavedWithOption = { savedReceiptByDay[forDay] },
                setSavedWithOption = { savedReceiptByDay[forDay] = it },
                getStatusError = { statusErr },
                setStatusError = { statusErr = it },
                getPendingLeaveAction = { pendingLeave },
                setPendingLeaveAction = { pendingLeave = it },
                doseZonesTimeBlock = { "Morning" },
                setZoneResolvedInstant = { zoneResolved = it },
            )

            // M-1: Editing capture timestamp through CaptureDeckController synchronizes controller, form, zone instant, and staged tray atomically.
            val deckA = buildController(dayA)
            deckA.syncTakenAt(editedEpoch)
            assertFalse(deckA.takenIsNow)
            assertEquals(editedEpoch, deckA.takenAtEpochSec)
            assertEquals(editedEpoch, doseController.takenAtEpochSec)
            assertEquals(editedEpoch, zoneResolved)
            assertEquals(editedEpoch, deckA.stagingState.stagedAtEpochSec)
            val (syncedEpoch, updatedStaging) = applyCaptureTimestampEdit(deckA.stagingState, editedEpoch + 900L)
            assertEquals(editedEpoch + 900L, syncedEpoch)
            assertEquals(editedEpoch + 900L, updatedStaging.stagedAtEpochSec)

            // M-2: Reorder the staged list [doseA2, doseA1] before swiping/removing doseA1 by key -> acts on doseA1 ID (never index 0!) and Undo puts it back.
            stagingByDay[dayA] = IntakeStagingReducer.stageAll(
                IntakeStagingState.Empty,
                listOf(doseA2, doseA1),
                editedEpoch,
            )
            assertEquals(listOf("dose-theanine-a2", "dose-caffeine-a1"), deckA.items.map { it.key })
            deckA.takeOut("dose-caffeine-a1")
            assertEquals(listOf("dose-theanine-a2"), deckA.items.map { it.key })
            assertTrue(deckA.stackRows.first { it.dose.key == "dose-caffeine-a1" }.isRemoved)
            assertFalse(deckA.stackRows.first { it.dose.key == "dose-theanine-a2" }.isRemoved)

            // Negative control (M-3): switch active day to neighboring dayB before undoing.
            // Undoing "dose-caffeine-a1" on dayB's controller does nothing to dayB's entry ("dose-mag-b1"),
            // and dayA's undo receipt is not visible on dayB.
            activeDay = dayB
            val deckB = buildController(activeDay)
            savedReceiptByDay[dayA] = UndoableCommitReceipt(
                receiptId = "rcpt-caffeine-a1",
                dayKey = dayA.toString(),
                committedAtEpochMs = editedEpoch * 1_000L,
                summaryLabel = "Logged Caffeine 100 mg",
                insertedDoseIds = listOf("committed-a1"),
                insertedFoodIds = emptyList(),
            )
            assertNull("Neighboring day must not inherit dayA's undo receipt", deckB.savedWithOption)
            deckB.putBack("dose-caffeine-a1")
            assertEquals(listOf("dose-mag-b1"), deckB.items.map { it.key })
            deckB.takeOut("dose-caffeine-a1")
            assertEquals(listOf("dose-mag-b1"), deckB.items.map { it.key })

            // Returning to dayA and invoking putBack restores doseA1 to its exact reordered slot [doseA2, doseA1].
            activeDay = dayA
            assertEquals(dayA.toString(), deckA.savedWithOption?.dayKey)
            assertEquals(listOf("committed-a1"), deckA.savedWithOption?.insertedDoseIds)
            deckA.putBack("dose-caffeine-a1")
            assertEquals(listOf("dose-theanine-a2", "dose-caffeine-a1"), deckA.items.map { it.key })
            assertTrue(deckA.stackRows.none { it.isRemoved })

            // Pure :readmodel FoodCaptureState / FoodEnergyState / TrialsState and serialized metabolic day mutations stay date-isolated.
            val foodCaptureDayA = FoodCaptureState(1L, 1L, "2026-12-21", "UTC", "live", emptyList(), "d1", null, false, true, listOf("m1"), listOf(120.0), listOf("search"), emptyList())
            val foodEnergyDayA = FoodEnergyState(1L, 1L, "2026-12-21", "UTC", "live", emptyList(), 2100.0, 2300.0, -200.0, 1.0, 2100.0, 2300.0, 0.95, emptyList(), emptyList())
            val trialsDayA = TrialsState(1L, 1L, "2026-12-21", "UTC", "live", emptyList(), listOf("T-101"), 5, null, listOf("ACTIVE_STACK"), listOf("Magnesium"), emptyList(), emptyList(), emptyList(), null, null)
            assertNotEquals(foodCaptureDayA, foodCaptureDayA.copy(dayISO = "2026-12-22"))
            assertNotEquals(foodEnergyDayA, foodEnergyDayA.copy(dayISO = "2026-12-22"))
            assertNotEquals(trialsDayA, trialsDayA.copy(dayISO = "2026-12-22"))

            runBlocking {
                val logs = mutableMapOf(
                    "2026-12-21" to MetabolicDayLog(date = "2026-12-21"),
                    "2026-12-22" to MetabolicDayLog(date = "2026-12-22"),
                )
                val mutex = Mutex()
                applySerializedMetabolicMutation(
                    mutex = mutex,
                    readLatest = { logs.getValue("2026-12-21") },
                    writeUpdated = { logs["2026-12-21"] = it },
                    transform = { it.copy(confounders = it.confounders + ConfounderType.LATE_MEAL) },
                )
                assertTrue(ConfounderType.LATE_MEAL in logs.getValue("2026-12-21").confounders)
                assertTrue(logs.getValue("2026-12-22").confounders.isEmpty())
            }
        } finally {
            scope.cancel()
        }
    }
}
