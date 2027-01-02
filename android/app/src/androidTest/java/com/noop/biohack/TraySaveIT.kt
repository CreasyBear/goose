package com.noop.biohack

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.NoopApplication
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreFood
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRuntime
import com.noop.core.CoreShadowHost
import com.noop.core.IsolatedStoreRunner
import com.noop.data.buildCheckInCaffeineDoseEvent
import com.noop.data.saveCheckInCaffeine
import com.noop.domain.logicalDay
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeUndoResult
import com.noop.ui.biohack.StagedIntakeItem
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Requires `-e isolatedStore true` so the native session opens in the runner's scratch directory before app startup.
 *
 * One tap that saves more than one dose, through the app's own save and Undo, the packaged core and a journal file on the
 * disk. Every one of them is one `biohack.commitDoseStack`.
 *
 * The mixed tray is a dose from a `★` recipe and one added by hand, drawn from a vial. Then a tray that is one group, and
 * the caffeine of a check-in.
 */
@RunWith(AndroidJUnit4::class)
class TraySaveIT {
    private val runner = InstrumentationRegistry.getInstrumentation() as IsolatedStoreRunner
    private val context = checkNotNull(runner.fixture) { "TraySaveIT requires -e isolatedStore true" }
    private val zone: ZoneId = ZoneId.of("UTC")
    private val folder = File(context.filesDir, "tray-save-${UUID.randomUUID()}")
    private var ownsFolder = false
    private val journal = File(folder, "journal.sqlite")
    private val nowSec = System.currentTimeMillis() / 1_000L
    private val takenAt = nowSec - 600L
    private lateinit var store: CoreBiohackStore
    private lateinit var vial: CoreBiohack.ReconstituteVialResponse
    private lateinit var tray: List<StagedIntakeItem.Dose>

    private fun zoneRecord() = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))

    @Before
    fun openAJournalWithOneVial() = runBlocking {
        assertNull(CoreBiohack.callSeam)
        assertTrue("the test APK must include the shared core", CoreBiohack.available)
        // food.takeBack requires the native reader even when the tray contains only doses.
        // The session and its SQLite inspection handle belong to the runner for the entire process.
        val root = context.filesDir.canonicalFile
        assertEquals(context.cacheDir.canonicalFile, root.parentFile)
        assertTrue(CoreShadowHost.openStore(context, "core-dao"))
        assertTrue(CoreShadowHost.running)
        assertEquals("core-dao", CoreRuntime.readerScope.activeDeviceId)
        val nativeFile = File(checkNotNull(runner.openFixtureDb().path))
        assertEquals(File(root, "core/noop-core.sqlite"), nativeFile.canonicalFile)
        val day = logicalDay(Instant.ofEpochSecond(takenAt).atZone(zone)).toString()
        assertEquals(day, CoreFood.dayUncached(day)?.day)

        check(folder.mkdir())
        ownsFolder = true
        CoreBiohack.ensureSchema(dbPath = journal.absolutePath, zone = zoneRecord(), nowEpochSec = nowSec)
        // 10 mg in 2 mL, mixed an hour before the dose.
        vial = CoreBiohack.reconstituteVial(
            CoreBiohack.ReconstituteVialArgs(
                dbPath = journal.absolutePath,
                zone = zoneRecord(),
                compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
                label = "Vial A",
                vialMg = 10.0,
                diluentMl = 2.0,
                targetDoseAmount = 2.5,
                targetDoseUnit = DoseUnit.MG,
                shelfLifeDays = 28,
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                reconstitutedAtEpochSec = takenAt - 3_600L,
            ),
        )
        store = CoreBiohackStore(
            BiohackStoreHandle(
                mode = BiohackStoreMode.LIVE,
                dbPath = journal.absolutePath,
                zoneId = zone,
                generation = NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L,
                ownerContext = null,
            ),
        )
        // Made once: the two sends of one tap carry the same ids.
        tray = listOf(
            StagedIntakeItem.Dose(
                key = "dose:recipe",
                compoundSpec = ClinicalCatalog.CAFFEINE,
                label = "Caffeine",
                quantity = DoseQuantity(100.0, DoseUnit.MG),
                stackRecipe = StackRecipe("Morning", "morning"),
            ),
            StagedIntakeItem.Dose(
                key = "dose:vial",
                compoundSpec = ClinicalCatalog.TIRZEPATIDE_SC,
                label = "Tirzepatide",
                quantity = DoseQuantity(2.5, DoseUnit.MG),
                route = Route.SUBCUTANEOUS,
                injectionSite = "LEFT_QUAD",
                injectionSiteSource = "userPicked",
                lotId = vial.lotId,
                presetId = vial.presetId,
                isInjectableOrVial = true,
            ),
        )
    }

    @After
    fun removeTheJournal() {
        if (!ownsFolder) return
        try {
            if (::store.isInitialized) store.close()
        } finally {
            BiohackFileGate.journal.swiftSide {
                CoreRuntime.releaseBiohackStoreIfLoaded(journal.absolutePath)
                check(folder.deleteRecursively()) { "Could not remove the tray fixture" }
            }
        }
    }

    /** The tap on Log, with the flags the Log dose sheet gives its tray. */
    private suspend fun save(items: List<StagedIntakeItem> = tray) = IntakeCommitExecutor.commit(
        items = items,
        takenAtEpochSec = takenAt,
        dayKey = logicalDay(Instant.ofEpochSecond(takenAt).atZone(zone)).toString(),
        mealSlot = null,
        biohackStore = store,
        foodBackend = CoreFoodIntakeBackend(context),
        zone = zone,
        groupDoses = true,
    )

    private suspend fun leftInTheVial(): Double = CoreBiohack.vialBench(
        dbPath = journal.absolutePath, zone = zoneRecord(), nowEpochSec = nowSec, compoundId = ClinicalCatalog.TIRZEPATIDE_SC.id,
    ).lots.single { it.id == vial.lotId }.remainingAmount

    private suspend fun openReceipts() = CoreBiohack.openReceipts(journal.absolutePath, zoneRecord(), System.currentTimeMillis())

    // Commit uses the explicit store handle. Even dose-only Undo goes through food.takeBack,
    // whose normal application binding would open the process journal instead of this fixture.
    private fun inTrayJournal(checks: suspend () -> Unit) = runBlocking {
        val path = store.storeHandle.dbPath
        assertEquals(journal.absolutePath, path)
        assertTrue(journal.isFile && journal.canonicalFile.parentFile == folder.canonicalFile)
        assertTrue(journal.canonicalFile != File(CoreBiohack.defaultDbPath(context)).canonicalFile)
        val original = CoreFood.journal
        try {
            CoreFood.journal = { CoreFood.MealJournal(path) }
            assertEquals(path, CoreFood.journal?.invoke()?.path)
            checks()
        } finally {
            CoreFood.journal = original
        }
    }

    @Test
    fun aSavedTrayIsTwoRowsAndADrawAndUndoPutsAllThreeBack() = inTrayJournal {
        assertEquals(10.0, leftInTheVial(), 1e-6)

        val receipt = save()

        val rows = store.listAllDoses()
        assertEquals("the receipt names what is stored", receipt.insertedDoseIds.toSet(), rows.map { it.id }.toSet())
        assertEquals(2, rows.size)
        val caffeine = rows.single { it.compoundId == ClinicalCatalog.CAFFEINE.id }
        assertEquals(100.0, caffeine.doseAmount, 0.0)
        assertEquals(DoseUnit.MG, caffeine.doseUnit)
        assertEquals(takenAt, caffeine.takenAtEpochSec)
        val injected = rows.single { it.compoundId == ClinicalCatalog.TIRZEPATIDE_SC.id }
        assertEquals(2.5, injected.doseAmount, 0.0)
        assertEquals(DoseUnit.MG, injected.doseUnit)
        assertEquals(takenAt, injected.takenAtEpochSec)
        assertEquals(vial.lotId, injected.lotId)
        assertEquals("LEFT_QUAD", injected.injectionSite)
        assertEquals("the recipe's dose keeps its group", StackRecipe("Morning", "morning"), caffeine.stack?.recipe)
        assertEquals("and the other is in none", null, injected.stack)
        assertEquals("one receipt for the tap", 1, openReceipts().size)
        assertEquals(7.5, leftInTheVial(), 1e-6)

        val undone = receipt.undo(enforceWindow = false)

        assertTrue("$undone", undone is IntakeUndoResult.Undone)
        assertTrue(receipt.receiptId !in store.recoveries())
        assertEquals(emptyList<DoseEvent>(), store.listAllDoses())
        assertEquals(10.0, leftInTheVial(), 1e-6)
    }

    @Test
    fun theSameSaveSentTwiceIsOneReceiptAndTwoRows() = inTrayJournal {
        val first = save()

        val again = save()

        assertEquals("Already logged", again.summaryLabel)
        assertTrue("the second send stored nothing", again.insertedDoseIds.isEmpty())
        assertEquals(first.insertedDoseIds.toSet(), store.listAllDoses().map { it.id }.toSet())
        assertEquals(2, store.listAllDoses().size)
        assertEquals(1, openReceipts().size)
        assertEquals("the vial was drawn from once", 7.5, leftInTheVial(), 1e-6)
    }

    @Test
    fun aTrayOfOneGroupIsStoredUnderItsNameWithOneReceipt() = inTrayJournal {
        val items = listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.L_THEANINE).map { spec ->
            StagedIntakeItem.Dose(key = "dose:${spec.id}", compoundSpec = spec, label = spec.name, quantity = spec.defaultDose)
        }

        val receipt = save(items)

        val rows = store.listAllDoses()
        assertEquals(2, rows.size)
        assertEquals("${items[0].label} + ${items[1].label}", rows.first().stack?.recipe?.name)
        assertEquals(rows.map { it.id }.toSet(), rows.first().stack?.memberIds?.toSet())
        assertEquals("one receipt for the tap", 1, openReceipts().size)
        assertTrue(receipt.undo(enforceWindow = false) is IntakeUndoResult.Undone)
        assertTrue(receipt.receiptId !in store.recoveries())
        assertEquals(emptyList<DoseEvent>(), store.listAllDoses())
    }

    @Test
    fun aCheckInSavedAgainLeavesACorrectedDoseAndARemovedOneAlone() = runBlocking {
        val coffee = buildCheckInCaffeineDoseEvent(
            logicalDay(Instant.ofEpochSecond(takenAt).atZone(zone)).toString(), 0,
            CaffeineDoseProposal(count = 2, doseMgEach = 80.0, inferredEpochSec = takenAt, label = "Coffee"), zone,
        )
        assertEquals(emptyList<DoseEvent>(), store.saveCheckInCaffeine(listOf(coffee), "form-1", zone))
        assertEquals(160.0, store.getDoseById(coffee.id)!!.doseAmount, 0.0)
        store.updateDose(store.getDoseById(coffee.id)!!.copy(doseMg = 40.0, doseAmount = 40.0))

        assertEquals(listOf(coffee), store.saveCheckInCaffeine(listOf(coffee), "form-2", zone))
        assertEquals("the correction stays", 40.0, store.getDoseById(coffee.id)!!.doseAmount, 0.0)

        store.deleteDose(coffee.id)
        assertEquals(listOf(coffee), store.saveCheckInCaffeine(listOf(coffee), "form-3", zone))
        assertEquals("a removed dose stays removed", emptyList<DoseEvent>(), store.listAllDoses())
    }
}
