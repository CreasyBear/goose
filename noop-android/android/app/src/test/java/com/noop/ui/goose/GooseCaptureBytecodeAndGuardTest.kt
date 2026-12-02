package com.noop.ui.goose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.io.File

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

    private fun locateGooseSourceDir(): File {
        val candidates = listOf(
            File("src/main/java/com/noop/ui/goose"),
            File("app/src/main/java/com/noop/ui/goose"),
            File("android/app/src/main/java/com/noop/ui/goose"),
            File("noop-android/android/app/src/main/java/com/noop/ui/goose"),
        )
        return requireNotNull(candidates.firstOrNull { it.isDirectory }) {
            "Unable to locate com/noop/ui/goose source directory"
        }
    }

    private fun locateCompiledGooseClassDirs(): List<File> {
        val roots = listOf(
            File("build/tmp/kotlin-classes"),
            File("app/build/tmp/kotlin-classes"),
            File("android/app/build/tmp/kotlin-classes"),
            File("noop-android/android/app/build/tmp/kotlin-classes"),
        ).filter { it.isDirectory }
        return roots.flatMap { root ->
            root.listFiles().orEmpty()
                .filter { it.isDirectory && !it.name.contains("UnitTest", ignoreCase = true) }
                .map { File(it, "com/noop/ui/goose") }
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
    fun laneACaptureFilesPassTokenEpistemicAndLegacyDialogRetirementGuards() {
        val gooseDir = locateGooseSourceDir()
        val newCaptureFiles = listOf(
            "GooseCaptureModels.kt",
            "GooseFoodLoggerScreen.kt",
            "GooseFoodPlateDock.kt",
            "GooseFoodSubViews.kt",
            "GooseDoseLoggerScreen.kt",
            "GooseFoodCaptureSheet.kt",
            "GooseIntakeCaptureSheet.kt",
            "GoosePkDoseSheet.kt",
        )

        val forbiddenPatterns = listOf(
            Regex("""\btap\s+to\b""", RegexOption.IGNORE_CASE),
            Regex("""\bColor\s*\(\s*0[xX]"""),
            Regex("""\bColor\.(White|Black|Red|Green|Blue|Yellow|Gray)\b"""),
            Regex("""\bfontSize\s*=\s*[^\n,]*\.sp\b"""),
            Regex("""safe\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""legal\s+to\s+drive""", RegexOption.IGNORE_CASE),
            Regex("""sobriety\s+confirmed""", RegexOption.IGNORE_CASE),
            Regex("""\btake\s+\d+\s*(mg|mcg|µg|g|iu)\b""", RegexOption.IGNORE_CASE),
        )

        for (fileName in newCaptureFiles) {
            val file = File(gooseDir, fileName)
            assertTrue("Expected $fileName to exist", file.isFile)
            val src = file.readText(Charsets.UTF_8)
            for (rx in forbiddenPatterns) {
                assertFalse("Guard violation in $fileName matching '${rx.pattern}'", rx.containsMatchIn(src))
            }
            assertFalse("$fileName must never use bare runCatching(", src.contains("runCatching("))
            assertFalse("$fileName must never use bare runCatching {", src.contains("runCatching {"))
        }

        // Verify legacy hostile modals are retired
        val foodEnergySrc = File(gooseDir, "GooseFoodEnergyScreen.kt").readText(Charsets.UTF_8)
        assertFalse("Legacy FoodEntryEditDialog AlertDialog must be deleted", foodEnergySrc.contains("fun FoodEntryEditDialog"))
        assertTrue("GooseFoodEnergyScreen must wire GooseLoggedFoodEditor", foodEnergySrc.contains("GooseLoggedFoodEditor("))
        assertTrue("GooseFoodEnergyScreen must reconcile PkFoodSyncEngine", foodEnergySrc.contains("PkFoodSyncEngine.reconcileDay("))

        val nutritionPanelSrc = File(gooseDir, "GooseNutritionPanel.kt").readText(Charsets.UTF_8)
        assertFalse("Legacy QuickMealLogDialog AlertDialog must be deleted", nutritionPanelSrc.contains("fun QuickMealLogDialog"))
        assertTrue("GooseNutritionPanel fallback must open GooseFoodCaptureSheet", nutritionPanelSrc.contains("GooseFoodCaptureSheet("))

        val plateDockSrc = File(gooseDir, "GooseFoodPlateDock.kt")
        assertNotNull(plateDockSrc)
        val plateDockText = plateDockSrc.readText(Charsets.UTF_8)
        assertTrue(
            "Dual-tone Plate progress bar drawWithCache must be wrapped inside remember(...)",
            plateDockText.contains("val staticDrawModifier = remember("),
        )
        assertTrue(
            "L-1: GooseLoggedFoodEditor full-screen Dialog must apply statusBarsPadding()",
            plateDockText.contains(".statusBarsPadding()"),
        )
        assertFalse(
            "L-4: GooseNutritionPanel must not retain dead onQuickLogMeal parameter",
            nutritionPanelSrc.contains("onQuickLogMeal"),
        )
    }

    @Test
    fun r2CarbonAuditGuards_m1TimestampSync_m2SwipeKeying_m3DateKeyedUndo() {
        val gooseDir = locateGooseSourceDir()
        val doseLoggerSrc = File(gooseDir, "GooseDoseLoggerScreen.kt").readText(Charsets.UTF_8)
        val foodLoggerSrc = File(gooseDir, "GooseFoodLoggerScreen.kt").readText(Charsets.UTF_8)
        val intakeSheetSrc = File(gooseDir, "GooseIntakeCaptureSheet.kt").readText(Charsets.UTF_8)
        val foodEnergySrc = File(gooseDir, "GooseFoodEnergyScreen.kt").readText(Charsets.UTF_8)
        val pkScreenSrc = File(gooseDir, "GoosePkScreen.kt").readText(Charsets.UTF_8)
        val labScreenSrc = File(gooseDir, "GooseLabScreen.kt").readText(Charsets.UTF_8)

        // M-1: DoseQuickTimeStrip must synchronize staged tray timestamp & unified sheet must thread takenAtEpochSec into DoseLogger
        assertFalse(
            "M-1: DoseQuickTimeStrip must not mutate controller.takenAtEpochSec without syncing activeStaging",
            doseLoggerSrc.contains("onChange = { controller.takenAtEpochSec = it }"),
        )
        assertTrue(
            "M-1: GooseIntakeCaptureSheet must pass initialAtEpochSec = takenAtEpochSec to GooseDoseLoggerScreen",
            Regex("""GooseDoseLoggerScreen\s*\([\s\S]*?initialAtEpochSec\s*=\s*takenAtEpochSec""").containsMatchIn(intakeSheetSrc),
        )
        assertFalse(
            "M-1: GooseFoodLoggerScreen plateSnapshot must use effective staging timestamp rather than raw controller.takenAtEpochSec",
            foodLoggerSrc.contains("mealEpochSec = controller.takenAtEpochSec"),
        )

        // M-2: SwipeToDismissBox inside MealTimelineGroup must be keyed by entry.id with rememberUpdatedState(entry)
        assertTrue(
            "M-2: MealTimelineGroup must wrap SwipeToDismissBox in key(entry.id)",
            Regex("""meal\.entries\.forEachIndexed\s*\{\s*idx,\s*entry\s*->\s*key\(entry\.id\)""").containsMatchIn(foodEnergySrc),
        )
        assertTrue(
            "M-2: MealTimelineGroup must bind rememberUpdatedState(entry) for SwipeToDismissBox callbacks",
            foodEnergySrc.contains("rememberUpdatedState(entry)"),
        )

        // M-3: Active 5s undo snackbar receipts must be keyed/cleared across date switches
        assertTrue(
            "M-3: GooseFoodEnergyScreen pendingUndoReceipt must be keyed by activeDayKey",
            foodEnergySrc.contains("var pendingUndoReceipt by remember(activeDayKey)"),
        )
        assertTrue(
            "M-3: GoosePkScreen pendingUndoReceipt must be keyed by activeDate",
            pkScreenSrc.contains("var pendingUndoReceipt by remember(activeDate)"),
        )
        assertTrue(
            "M-3: GooseLabScreen labStackUndoReceipt must be keyed by dayKey",
            labScreenSrc.contains("var labStackUndoReceipt by remember(dayKey)"),
        )
    }
}
