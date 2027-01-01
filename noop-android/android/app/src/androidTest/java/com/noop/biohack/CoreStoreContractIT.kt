package com.noop.biohack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseSchedule
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.TitrationStep
import com.noop.corebridge.WidgetsAdapter
import com.noop.data.DueReads
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.ui.biohack.CoreFoodIntakeBackend
import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.biohack.formatPkChipLabel
import com.noop.ui.capture.CaptureOption
import com.noop.ui.capture.PkStackBundleResolver
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Real arm64 `libgoose_core.so` instrumentation suite verifying:
 * 1. Full shared [BiohackStoreContract] parity against real SQLite + Swift Core.
 * 2. Phase 4 JNI ops (`ensureSchema`, `doseCommitPreview`, `commitDose`, `openReceipts`,
 *    `vitalBands`, `foodTargets`, `checkinSummary`, `adherenceCalendar`).
 * 3. End-to-end `enterKotlinSide` release hook (`eval-loop1-r4-opus56.md` §3 note 6):
 *    log dose -> export backup (crossing into Kotlin SQLite) -> log second dose -> verify BOTH exist!
 */
@RunWith(AndroidJUnit4::class)
class CoreStoreContractIT {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        assertTrue("libgoose_core.so must be available on arm64 emulator", CoreBiohack.available)
    }

    private fun newDbPath(prefix: String): String {
        val f = File(context.cacheDir, "${prefix}_${UUID.randomUUID()}.sqlite")
        f.parentFile?.mkdirs()
        return f.absolutePath
    }

    @Test
    fun builtInStackRouteChangeIsDetectedBeforeReplacingTheReopenedRow() = runBlocking {
        val path = newDbPath("stack_route")
        val at = Instant.parse("2026-12-08T09:00:00Z")
        val zone = ZoneOffset.UTC
        val generation = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L
        fun open() = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, path, zone, generation, null))
        val name = "Pre-Sleep Stack"
        val spec = ClinicalCatalog.MELATONIN_IR
        val other = ClinicalCatalog.L_THEANINE
        fun tray(route: Route) = listOf(
            StagedIntakeItem.Dose("first", spec, spec.name, spec.defaultDose, route),
            StagedIntakeItem.Dose("second", other, other.name, other.defaultDose),
        )
        suspend fun save(doses: List<StagedIntakeItem.Dose>, time: Instant) = open().use { store ->
            val receipt = IntakeCommitExecutor.commit(
                doses, time.epochSecond, "2026-12-08", null, store, CoreFoodIntakeBackend(context),
                zone = zone, nowEpochMs = time.toEpochMilli(), namedStack = name, groupDoses = true,
            )
            CaptureOption.savePreset(receipt, name, doses, time.epochSecond, store, Dispatchers.IO)
            assertEquals(null, receipt.secondaryFailure)
            assertEquals(2, receipt.insertedDoseIds.size)
        }
        fun savedRoute(store: BiohackStore): Route {
            val item = store.listStack().single { it.id == spec.id }
            assertEquals(spec.defaultDose.toCanonical(), item.defaultDoseMg, 0.0)
            return Route.entries.single { it.label == item.timingLabel.substringAfter('|').trim() }
        }
        try {
            CoreBiohack.ensureSchema(path, CoreGooseWire.ZoneRecord.of(zone, at), nowEpochSec = at.epochSecond)
            save(tray(Route.ORAL), at)
            val next = tray(Route.SUBLINGUAL)
            val affected = open().use { store ->
                assertEquals(Route.ORAL, savedRoute(store))
                assertEquals(Route.ORAL, store.listAllDoses().single { it.compoundId == spec.id }.recordedRoute)
                PkStackBundleResolver.amountsReplaced(name, next, store.listStack(), store.listPresets())
            }
            save(next, at.plusSeconds(600))
            open().use { store ->
                assertEquals(Route.SUBLINGUAL, savedRoute(store))
                val history = store.listAllDoses().filter { it.compoundId == spec.id }.sortedBy { it.takenAtEpochSec }
                assertEquals(listOf(Route.ORAL, Route.SUBLINGUAL), history.map { it.recordedRoute })
                assertTrue(PkStackBundleResolver.amountsReplaced(name, next, store.listStack(), store.listPresets()).isEmpty())
            }
            assertEquals(listOf(formatPkChipLabel(spec)), affected)
        } finally {
            BiohackFileGate.journal.kotlinSide {
                for (suffix in listOf("", "-wal", "-shm")) File(path + suffix).delete()
            }
        }
    }

    @Test
    fun normalTakeUsesNativeReceiptIdsForSingleAndPartialStackUndo() = runBlocking {
        val path = newDbPath("in_app_take")
        val at = Instant.parse("2026-12-08T09:00:00.137Z")
        val now = at.toEpochMilli()
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, at)
        val generation = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L
        try {
            CoreBiohack.ensureSchema(dbPath = path, zone = zone, nowEpochSec = at.epochSecond)
            CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, path, ZoneOffset.UTC, generation, null)).use { store ->
                val specs = listOf(ClinicalCatalog.CAFFEINE, ClinicalCatalog.MAGNESIUM_GLYCINATE, ClinicalCatalog.L_THEANINE)
                specs.forEachIndexed { index, spec ->
                    store.upsertSchedule(DoseSchedule("normal_$index", spec.id, at.epochSecond - 90_000L,
                        steps = listOf(TitrationStep(0, DoseQuantity(100.0, DoseUnit.MG), 24.0, 60))))
                }
                val due = CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(path, zone, at.epochSecond))
                val items = DueReads.day(due, specs).items.map {
                    it.drawnFrom(null).toConfirmation(at.epochSecond, ZoneOffset.UTC)
                }
                assertEquals(3, items.size)
                val single = store.takeDue(items.take(1), now)
                val first = single.doses.single()
                assertEquals(items.first().slotKey, first.slotKey)
                assertEquals(store.listAllDoses().single().id, first.doseId)
                assertTrue(first.doseId != items.first().doseEvent.id)
                val partial = store.takeDue(items.reversed(), now + 1)
                assertEquals(items.drop(1).reversed().map { it.slotKey }, partial.doses.map { it.slotKey })
                assertTrue(partial.takeId != single.takeId)
                assertTrue(store.takeDue(items, now + 2).isEmpty)
                val active = CoreBiohack.openReceipts(path, zone, now + 3)
                assertEquals(2, active.size)
                for ((take, stamp) in listOf(single to now, partial to now + 1)) {
                    val original = active.single { it.stackCaptureId == take.takeId }
                    assertEquals(stamp, original.commitUtcMs)
                    assertEquals(take.doses.map { it.doseId }.toSet(), original.doseIds.toSet())
                    for (saved in take.doses) {
                        val row = checkNotNull(store.getDoseById(saved.doseId))
                        assertEquals(saved.scheduleId, row.scheduleId)
                        assertEquals(saved.slotKey, row.externalRefId)
                    }
                }
                assertTrue(store.undoTake(partial, now + 4))
                assertEquals(first.doseId, store.listAllDoses().single().id)
                assertTrue(store.undoTake(single, now + 5))
                assertTrue(store.listAllDoses().isEmpty())
            }
        } finally {
            BiohackFileGate.journal.kotlinSide {
                for (suffix in listOf("", "-wal", "-shm")) File(path + suffix).delete()
            }
        }
    }

    @Test
    fun widgetTakeRecoversOnlyItsOriginalJournalReceiptAcrossTwoReopens() = runBlocking {
        val path = newDbPath("widget_take")
        val at = Instant.parse("2026-12-08T09:00:00.137Z")
        val now = at.toEpochMilli()
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, at)
        val generation = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L
        fun open() = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, path, ZoneOffset.UTC, generation, null))
        try {
            CoreBiohack.ensureSchema(dbPath = path, zone = zone, nowEpochSec = at.epochSecond)
            val original = open().use { store ->
                val spec = ClinicalCatalog.MAGNESIUM_GLYCINATE
                store.upsertSchedule(DoseSchedule(
                    "widget_it", spec.id, at.epochSecond - 90_000L,
                    steps = listOf(TitrationStep(0, DoseQuantity(200.0, DoseUnit.MG), 24.0, 60)),
                ))
                val revision = store.widgetRevision()
                val due = CoreBiohack.dueGroups(CoreBiohack.DueGroupsArgs(path, zone, at.epochSecond))
                val item = DueReads.day(due, listOf(spec)).items.single().drawnFrom(null)
                val key = WidgetTakeKey("android-take:${UUID.randomUUID()}",
                    WidgetsAdapter.digest("live|${item.slotKey}|$generation|$revision|$now"), generation, revision, now)
                assertEquals(WidgetTakeLookup.Missing, store.lookupWidgetTake(key, now))
                store.takeWidget(item.toConfirmation(at.epochSecond, ZoneOffset.UTC), key)
            }
            val key = checkNotNull(original.widget)
            val saved = original.doses.single()
            repeat(2) {
                BiohackFileGate.journal.kotlinSide { /* release the cached Swift handle */ }
                open().use { store ->
                    assertEquals(WidgetTakeLookup.Matched(original), store.lookupWidgetTake(key, now + 899_999))
                    assertEquals(WidgetTakeLookup.Stale, store.lookupWidgetTake(key.copy(payloadHash = "0".repeat(64)), now))
                    assertEquals(WidgetTakeLookup.Stale, store.lookupWidgetTake(key.copy(committedAtMs = now + 1), now + 1))
                    assertEquals(WidgetTakeLookup.Stale, store.lookupWidgetTake(key, now - 1))
                    assertEquals(WidgetTakeLookup.Stale, store.lookupWidgetTake(key, now + 900_000))
                    val dose = store.listAllDoses().single()
                    assertEquals(saved.doseId, dose.id)
                    assertEquals(saved.slotKey, dose.externalRefId)
                    assertEquals("widget_it", dose.scheduleId)
                    assertEquals(at.epochSecond, dose.takenAtEpochSec)
                    assertTrue(dose.lotId == null)
                }
            }
            open().use { store ->
                assertTrue(store.undoTake(original, now + 899_999))
                assertEquals(WidgetTakeLookup.Stale, store.lookupWidgetTake(key, now + 899_999))
                assertTrue(store.listAllDoses().isEmpty())
            }
        } finally {
            BiohackFileGate.journal.kotlinSide {
                for (suffix in listOf("", "-wal", "-shm")) File(path + suffix).delete()
            }
        }
    }

    @Test
    fun realCoreSatisfiesSharedBiohackStoreContract() = runBlocking {
        val dbPath = newDbPath("contract")
        val nowSec = 1_766_197_800L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        val schema = CoreBiohack.ensureSchema(dbPath = dbPath, zone = zone, nowEpochSec = nowSec)
        assertEquals(BiohackStoreProvider.DB_VERSION, schema.currentVersion)

        val vial = CoreBiohack.reconstituteVial(
            CoreBiohack.ReconstituteVialArgs(
                dbPath = dbPath,
                zone = zone,
                compoundId = "bpc_157",
                label = "Contract Lot",
                vialMg = 10.0,
                diluentMl = 2.0,
                targetDoseAmount = 0.25,
                targetDoseUnit = com.noop.biohack.pk.DoseUnit.MG,
                lowThresholdDoses = 4,
                shelfLifeDays = 28,
                route = com.noop.biohack.pk.Route.SUBCUTANEOUS,
                formulation = com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE,
                reconstitutedAtEpochSec = nowSec - 3_600L,
                deactivatePreviousLots = true,
            ),
        )
        val store = CoreBiohackStore(
            BiohackStoreHandle(
                mode = BiohackStoreMode.LIVE,
                dbPath = dbPath,
                zoneId = ZoneOffset.UTC,
                generation = com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L,
                ownerContext = null,
            ),
        )
        try {
            BiohackStoreContract.runAll(
                store,
                nowEpochSec = nowSec,
                seededLotId = vial.lotId,
                seededPresetId = vial.presetId,
            )
        } finally {
            store.close()
            File(dbPath).delete()
        }
    }

    @Test
    fun phase4CoreOpsAndReleaseHookRoundTripPreserveBothDoses() = runBlocking {
        val dbPath = newDbPath("phase4_ops")
        val nowMs = 1_766_197_800_000L
        val nowSec = nowMs / 1_000L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        try {
            val schema = CoreBiohack.ensureSchema(dbPath = dbPath, zone = zone, nowEpochSec = nowSec)
            assertEquals(BiohackStoreProvider.DB_VERSION, schema.currentVersion)

            // Pure ops: vitalBands, foodTargets, checkinSummary
            val bands = CoreGoose.vitalBands(
                listOf(
                    CoreGoose.VitalBandMetricInput(
                        metricKey = "hrv",
                        value = 64.0,
                        unit = "ms",
                        history = emptyList(),
                        populationLow = 40.0,
                        populationHigh = 120.0,
                    ),
                ),
            )
            assertEquals(1, bands.size)
            assertTrue(bands.first().isNone)
            assertEquals(null, bands.first().inUsualRange)

            val targets = CoreGoose.foodTargets(2_000.0)
            assertEquals(28.0, targets.fiberTargetGrams, 1e-6)
            assertEquals(25.0, targets.fiberFloorGrams, 1e-6)

            val checkin = CoreGoose.checkinSummary(answeredCount = 3, totalCount = 7)
            assertEquals(3, checkin.answered)
            assertEquals(7, checkin.total)

            // Preview -> commit first dose
            val draft1 = CoreBiohack.DoseDraftWire(
                requestId = "it_req_1_${UUID.randomUUID()}",
                compoundId = "caffeine",
                compoundName = "Caffeine",
                amount = CoreBiohack.DoseAmountDraftWire.Known(100.0, "mg"),
                route = "ORAL",
                formulation = "IMMEDIATE_RELEASE",
                whenDraft = CoreBiohack.DoseWhenDraftWire.Now,
                zoneId = "UTC",
            )
            val preview1 = CoreGoose.doseCommitPreview(draft = draft1, nowMs = nowMs, zone = zone, zoneId = "UTC")
            assertTrue("Expected zero blockers for valid oral dose", preview1.blockers.isEmpty())
            val commit1 = CoreBiohack.commitDose(
                dbPath = dbPath,
                zone = zone,
                draft = draft1,
                draftHash = preview1.draftHash,
                tapEpochMs = nowMs + 2_000L,
            )
            assertEquals("COMMITTED", commit1.status)
            assertTrue(CoreBiohack.openReceipts(dbPath = dbPath, zone = zone, nowMs = nowMs + 2_500L).isNotEmpty())

            // Exercise the REAL enterKotlinSide JNI release hook by crossing into Kotlin SQLite read/export!
            val backupFile = File(context.cacheDir, "release_hook_backup_${UUID.randomUUID()}.sqlite")
            try {
                BiohackFileGate.journal.kotlinSide {
                    File(dbPath).copyTo(backupFile, overwrite = true)
                    assertTrue(backupFile.isFile && backupFile.length() > 0L)
                }
            } finally {
                backupFile.delete()
            }

            // Log second dose AFTER Kotlin side released the cached Swift store
            val draft2 = draft1.copy(
                requestId = "it_req_2_${UUID.randomUUID()}",
                compoundId = "l_theanine",
                compoundName = "L-Theanine",
                amount = CoreBiohack.DoseAmountDraftWire.Known(200.0, "mg"),
            )
            val preview2 = CoreGoose.doseCommitPreview(draft = draft2, nowMs = nowMs + 5_000L, zone = zone, zoneId = "UTC")
            val commit2 = CoreBiohack.commitDose(
                dbPath = dbPath,
                zone = zone,
                draft = draft2,
                draftHash = preview2.draftHash,
                tapEpochMs = nowMs + 5_500L,
            )
            assertEquals("COMMITTED", commit2.status)

            // Verify BOTH doses exist after crossing Kotlin SQLite!
            val store = CoreBiohackStore(
                BiohackStoreHandle(BiohackStoreMode.READ_ONLY, dbPath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null),
            )
            try {
                assertNotNull("First dose must survive release hook", store.getDoseById(commit1.doseId))
                assertNotNull("Second dose must persist after release hook", store.getDoseById(commit2.doseId))
            } finally {
                store.close()
            }

            val cal = CoreBiohack.adherenceCalendar(
                CoreBiohack.AdherenceCalendarArgs(
                    dbPath = dbPath,
                    fromDayIso = "2026-12-01",
                    toDayIso = "2026-12-20",
                    nowEpochSec = nowSec,
                    zone = zone,
                ),
            )
            assertNotNull(cal)
            assertFalse(cal.fromDayIso.isBlank())
        } finally {
            File(dbPath).delete()
        }
    }

    @Test
    fun siteAndVialSelectionRoundTripUpdatesPreviewDrawSavedDoseAndDebitsVial() = runBlocking {
        val dbPath = newDbPath("site_vial_p0")
        val nowMs = 1_766_197_800_000L
        val nowSec = nowMs / 1_000L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        try {
            CoreBiohack.ensureSchema(dbPath = dbPath, zone = zone, nowEpochSec = nowSec)
            val vial = CoreBiohack.reconstituteVial(
                CoreBiohack.ReconstituteVialArgs(
                    dbPath = dbPath,
                    zone = zone,
                    compoundId = "bpc_157",
                    label = "BPC Test Vial",
                    vialMg = 10.0,
                    diluentMl = 2.0,
                    targetDoseAmount = 0.25,
                    targetDoseUnit = com.noop.biohack.pk.DoseUnit.MG,
                    lowThresholdDoses = 4,
                    shelfLifeDays = 28,
                    route = com.noop.biohack.pk.Route.SUBCUTANEOUS,
                    formulation = com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE,
                    reconstitutedAtEpochSec = nowSec - 3_600L,
                    deactivatePreviousLots = true,
                ),
            )
            assertEquals(5.0, vial.concentrationMgPerMl!!, 1e-6)
            assertEquals(5.0, vial.u100SyringeUnits, 1e-6)

            val benchBefore = CoreBiohack.vialBench(dbPath = dbPath, zone = zone, nowEpochSec = nowSec, compoundId = "bpc_157")
            val seededLot = benchBefore.lots.first { it.id == vial.lotId }
            val lotsJson = org.json.JSONArray().put(
                org.json.JSONObject()
                    .put("id", seededLot.id)
                    .put("compoundId", seededLot.compoundId)
                    .apply { seededLot.presetId?.let { put("presetId", it) } }
                    .put("label", seededLot.label)
                    .put("mode", seededLot.mode.name)
                    .put("initialAmount", seededLot.initialAmount)
                    .put("remainingAmount", seededLot.remainingAmount)
                    .put("lowThreshold", seededLot.lowThreshold)
                    .put("unitLabel", seededLot.unitLabel)
                    .apply { seededLot.vialMg?.let { put("vialMg", it) } }
                    .apply { seededLot.diluentMl?.let { put("diluentMl", it) } }
                    .apply { seededLot.expiresAtEpochSec?.let { put("expiresAtEpochSec", it) } }
                    .put("isActiveDraw", seededLot.isActiveDraw),
            )

            // 1. Confirmed site + active vial -> preview sentence, 5.0 U draw, saved DoseEvent fields, vial debit 10.0 -> 9.75
            val draftConfirmed = CoreBiohack.DoseDraftWire(
                requestId = "it_site_lot_confirmed_${UUID.randomUUID()}",
                compoundId = "bpc_157",
                compoundName = "BPC-157",
                amount = CoreBiohack.DoseAmountDraftWire.Known(0.25, "mg"),
                route = "SUBCUTANEOUS",
                formulation = "IMMEDIATE_RELEASE",
                site = CoreBiohack.SiteDecisionWire.Confirmed("LEFT_QUAD", "userPicked"),
                lot = CoreBiohack.LotDecisionWire.Confirmed(seededLot.id, seededLot.presetId, "userPicked"),
                whenDraft = CoreBiohack.DoseWhenDraftWire.Now,
                zoneId = "UTC",
            )
            val preview = CoreGoose.doseCommitPreview(draft = draftConfirmed, lotsJson = lotsJson, nowMs = nowMs, zone = zone, zoneId = "UTC")
            assertTrue("Expected zero blockers for active vial + valid site: ${preview.blockers}", preview.blockers.isEmpty())
            assertTrue("Sentence must describe compound/dose: ${preview.sentence}", preview.sentence.contains("0.25") && preview.sentence.contains("BPC", ignoreCase = true))
            val draw = preview.draw
            assertNotNull("Syringe draw MUST be populated when active lot is confirmed", draw)
            assertEquals("Expected 5.0 U for 0.25 mg at 5 mg/mL", 5.0, draw!!.units, 1e-3)
            assertEquals(0.05, draw.milliliters, 1e-4)

            val commit = CoreBiohack.commitDose(
                dbPath = dbPath,
                zone = zone,
                draft = draftConfirmed,
                draftHash = preview.draftHash,
                tapEpochMs = nowMs + 1_000L,
            )
            assertEquals("COMMITTED", commit.status)

            val ro = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.READ_ONLY, dbPath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null))
            try {
                val saved = ro.getDoseById(commit.doseId)
                assertNotNull("Saved dose must exist", saved)
                assertEquals("LEFT_QUAD", saved!!.injectionSite)
                assertEquals("userPicked", saved.injectionSiteSource)
                assertEquals(seededLot.id, saved.lotId)
                assertEquals(seededLot.presetId, saved.presetId)
            } finally {
                ro.close()
            }

            val benchAfterDebit = CoreBiohack.vialBench(dbPath = dbPath, zone = zone, nowEpochSec = nowSec + 2L, compoundId = "bpc_157")
            val lotAfterDebit = benchAfterDebit.lots.first { it.id == vial.lotId }
            assertEquals("Active vial must debit exactly 0.25 mg (10.0 -> 9.75)", 9.75, lotAfterDebit.remainingAmount, 1e-6)

            // 2. Unpicked site + lot (.notRecorded default) -> NO draw, null site/lot, ZERO vial debit!
            val draftDefault = draftConfirmed.copy(
                requestId = "it_site_lot_default_${UUID.randomUUID()}",
                site = CoreBiohack.SiteDecisionWire.NotRecorded,
                lot = CoreBiohack.LotDecisionWire.NotRecorded,
            )
            val previewDefault = CoreGoose.doseCommitPreview(draft = draftDefault, lotsJson = lotsJson, nowMs = nowMs + 3_000L, zone = zone, zoneId = "UTC")
            assertEquals("Unpicked lot must produce null syringe draw", null, previewDefault.draw)
            val commitDefault = CoreBiohack.commitDose(
                dbPath = dbPath,
                zone = zone,
                draft = draftDefault,
                draftHash = previewDefault.draftHash,
                tapEpochMs = nowMs + 4_000L,
            )
            assertEquals("COMMITTED", commitDefault.status)
            val ro2 = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.READ_ONLY, dbPath, ZoneOffset.UTC, com.noop.NoopApplication.writerAdmissionOrNull(context)?.currentGeneration() ?: 1L, null))
            try {
                val savedDefault = ro2.getDoseById(commitDefault.doseId)
                assertNotNull(savedDefault)
                assertEquals(null, savedDefault!!.injectionSite)
                assertEquals(null, savedDefault.lotId)
            } finally {
                ro2.close()
            }
            val benchAfterNoDebit = CoreBiohack.vialBench(dbPath = dbPath, zone = zone, nowEpochSec = nowSec + 5L, compoundId = "bpc_157")
            assertEquals("Unpicked lot must debit 0 mg (stays 9.75)", 9.75, benchAfterNoDebit.lots.first { it.id == vial.lotId }.remainingAmount, 1e-6)
        } finally {
            File(dbPath).delete()
        }
    }

    @Test
    fun allDoseUnitsPreviewAndCommitThroughPresenterMapping() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val dbPath = File(context.cacheDir, "core_units_${UUID.randomUUID()}.sqlite").absolutePath
        val nowMs = 1_766_197_800_000L
        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochMilli(nowMs))
        val emptyLots = org.json.JSONArray()
        try {
            CoreBiohack.ensureSchema(dbPath, zone, nowEpochSec = nowMs / 1_000L)
            com.noop.biohack.pk.DoseUnit.entries.forEachIndexed { idx, unit ->
                val draft = CoreBiohack.DoseDraftWire(
                    requestId = "it_unit_${unit.name}_${UUID.randomUUID()}",
                    compoundId = "bpc_157",
                    compoundName = "BPC-157",
                    amount = CoreBiohack.DoseAmountDraftWire.Known(1.0, unit.name),
                    route = "ORAL",
                    formulation = "IMMEDIATE_RELEASE",
                    site = CoreBiohack.SiteDecisionWire.NotRecorded,
                    lot = CoreBiohack.LotDecisionWire.NotRecorded,
                    whenDraft = CoreBiohack.DoseWhenDraftWire.Now,
                    zoneId = "UTC",
                )
                val preview = CoreGoose.doseCommitPreview(
                    draft = draft,
                    lotsJson = emptyLots,
                    nowMs = nowMs + idx * 1_000L,
                    zone = zone,
                    zoneId = "UTC",
                )
                assertTrue("Unit ${unit.name} blockers: ${preview.blockers}", preview.blockers.isEmpty())
                val commit = CoreBiohack.commitDose(
                    dbPath = dbPath,
                    zone = zone,
                    draft = draft,
                    draftHash = preview.draftHash,
                    tapEpochMs = nowMs + idx * 1_000L,
                )
                assertEquals("COMMITTED for ${unit.name}", "COMMITTED", commit.status)
            }
        } finally {
            File(dbPath).delete()
        }
    }
}
