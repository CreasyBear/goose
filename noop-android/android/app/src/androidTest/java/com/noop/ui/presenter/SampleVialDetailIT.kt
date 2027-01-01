package com.noop.ui.presenter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.IntentFilter
import android.os.Handler
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.test.core.app.ApplicationProvider
import com.noop.NoopApplication
import com.noop.biohack.BiohackFileGate
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.core.CoreRuntime
import com.noop.core.CoreStoreError
import com.noop.core.StoreFailure
import com.noop.data.GoldenFixtureBoot
import com.noop.domain.GooseSessionClocks
import com.noop.sample.SampleContext
import com.noop.ui.biohack.VialsPage
import com.noop.ui.designsystem.GooseTheme
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SampleVialDetailIT {
    private val zone = ZoneId.of("Australia/Perth")
    private val at = LocalDate.of(2026, 12, 22).atTime(21, 0).atZone(zone).toInstant()
    private val clock = CoreGooseWire.ZoneRecord.of(zone, at)

    private fun withVial(checks: suspend (NoopApplication, StoredVial) -> Unit) = runBlocking {
        val host = ApplicationProvider.getApplicationContext<Context>()
        val root = File(host.cacheDir, "vial-${UUID.randomUUID()}")
        val sandbox = SampleContext.of(object : ContextWrapper(host) {
            override fun getNoBackupFilesDir() = root
        })
        val app = object : NoopApplication() {
            override fun getApplicationContext(): Context = this
            override fun getDatabasePath(name: String) = sandbox.getDatabasePath(name)
            override fun getAssets() = sandbox.assets
            override fun getNoBackupFilesDir() = sandbox.noBackupFilesDir
            override fun getFilesDir() = sandbox.filesDir
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: Handler?, flags: Int) =
                sandbox.registerReceiver(receiver, filter, broadcastPermission, scheduler, flags)
            override fun registerReceiver(receiver: BroadcastReceiver?, filter: IntentFilter, broadcastPermission: String?, scheduler: Handler?) =
                sandbox.registerReceiver(receiver, filter, broadcastPermission, scheduler)
            override fun unregisterReceiver(receiver: BroadcastReceiver) = sandbox.unregisterReceiver(receiver)
        }
        val previous = GoldenFixtureBoot.processNameOverride
        val generation = CoreRuntime.BiohackAdmission.generationVerifier
        val barrier = CoreRuntime.BiohackAdmission.startupBarrierOpen
        val restore = CoreRuntime.BiohackAdmission.scopedRestoreVerifier
        try {
            GoldenFixtureBoot.processNameOverride = host.packageName + SampleContext.PROCESS_SUFFIX
            assertTrue(app.isSampleProcess)
            assertFalse(app.writerAdmission.isSampleMode)
            assertNull(CoreBiohack.callSeam)
            withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, zone))) {
                val store = BiohackStoreProvider.openOrShut(app)
                val path = checkNotNull(BiohackStoreProvider.handleOf(store)).dbPath
                check(File(path).startsWith(root) && path == CoreBiohack.defaultDbPath(app))
                val draft = CoreBiohack.VialDraft(
                    compoundId = "semaglutide_sc", amount = 10.0, unit = DoseUnit.MG, diluentMl = 2.0,
                    leftByHand = 9.75, dose = 0.25, doseUnit = DoseUnit.MG, mixedDayIso = "2026-12-18", useWithinDays = 30,
                )
                val saved = CoreBiohack.saveVial(draft, at.epochSecond, clock, path)
                val revision = CoreBiohack.journalRevision(path, clock, at.epochSecond)
                val lot = SupplyReads.vials(app, zone).lots.single()
                assertEquals(saved.lotId, lot.id)
                assertEquals(9.75, lot.remainingAmount, 0.0)
                checks(app, lot)
                assertEquals(revision, CoreBiohack.journalRevision(path, clock, at.epochSecond))
                assertEquals(lot, SupplyReads.vials(app, zone).lots.single())
            }
        } finally {
            app.appIoScope.cancel()
            BiohackStoreProvider.startOver()
            CoreRuntime.BiohackAdmission.generationVerifier = generation
            CoreRuntime.BiohackAdmission.startupBarrierOpen = barrier
            CoreRuntime.BiohackAdmission.scopedRestoreVerifier = restore
            GoldenFixtureBoot.processNameOverride = previous
            BiohackFileGate.journal.kotlinSide { root.deleteRecursively() }
        }
    }

    @Test fun fixedSampleReadsOnlyTheStoredVialWithoutGrantingAWritablePreview() = withVial { app, lot ->
        val idOnly = CoreBiohack.VialDraft(vialId = lot.id)
        val source = checkNotNull(SupplyReads.vialSource(app))
        suspend fun rejects(reason: CoreStoreError, call: suspend () -> Unit) {
            val error = runCatching { call() }.exceptionOrNull()
            assertEquals(reason, (error as? StoreFailure)?.reason)
        }
        val shown = withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(at, zone, isSample = true))) {
            val answer = SupplyReads.vialDraft(app, zone, idOnly, source)
            assertEquals(lot.label, answer.now.name)
            assertEquals(lot.compoundId, answer.now.compoundId)
            assertEquals("2026-12-18", answer.now.mixedDayIso)
            assertEquals("2027-01-17", answer.now.lastDayIso)
            assertEquals(9.75, answer.now.left)
            assertEquals(5.0, answer.now.strengthPerMl)
            assertEquals(0.25, answer.now.doseAmount)
            assertEquals(DoseUnit.MG, answer.now.doseUnit)
            rejects(CoreStoreError.Stale) { SupplyReads.vialDraft(app, zone, idOnly, source + 1) }
            rejects(CoreStoreError.Refused) { SupplyReads.vialDraft(app, zone, idOnly.copy(amount = 20.0), source) }
            rejects(CoreStoreError.Refused) { SupplyReads.vialDraft(app, zone, CoreBiohack.VialDraft(), source) }
            rejects(CoreStoreError.Refused) { SupplyReads.vialDraft(app, ZoneId.of("UTC"), idOnly, source) }
            rejects(CoreStoreError.Refused) { SupplyReads.saveVial(app, zone, answer) }
            rejects(CoreStoreError.Refused) { SupplyReads.deleteVial(app, zone, lot.id) }
            answer
        }
        rejects(CoreStoreError.Refused) { SupplyReads.saveVial(app, zone, shown) }
    }

    @Test fun fixedSampleOpensTheListedVialWithoutEditOrDelete() = mount(fixedSample = true)

    @Test fun refusedReadShowsNoInventedValuesAndRetryRestoresOrdinaryEditing() = mount(fixedSample = false)

    @OptIn(ExperimentalTestApi::class)
    private fun mount(fixedSample: Boolean) = withVial { app, lot ->
        val session = GooseSessionClocks.fixed(at, zone, isSample = fixedSample)
        runComposeUiTest(effectContext = GooseSessionClocks.element(session)) {
            setContent {
                val host = LocalContext.current
                val context = remember(host) {
                    object : ContextWrapper(host) { override fun getApplicationContext(): Context = app }
                }
                CompositionLocalProvider(LocalContext provides context) {
                    GooseTheme { VialsPage(back = {}, openRecipes = {}, openCompounds = {}) }
                }
            }
            val tag = "vialBench.vial.${lot.id}"
            waitUntil(10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
            val add = onNodeWithText("Add vial")
            if (fixedSample) add.assertIsNotEnabled() else add.assertIsEnabled()
            if (!fixedSample) app.writerAdmission.closeStartupBarrier()
            try {
                onNodeWithTag(tag).assertIsEnabled().performClick()
                if (!fixedSample) {
                    waitUntil(10_000) { onAllNodesWithText("Try again").fetchSemanticsNodes().isNotEmpty() }
                    onNodeWithText("Not mixed").assertDoesNotExist()
                    onNodeWithText("Not set").assertDoesNotExist()
                    onNodeWithTag("vialForm.delete").assertDoesNotExist()
                }
            } finally {
                if (!fixedSample) app.writerAdmission.openStartupBarrier()
            }
            if (!fixedSample) onNodeWithText("Try again").performClick()
            waitUntil(10_000) { onAllNodesWithText("Fri 18 Dec").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Sun 17 Jan").assertExists()
            onNodeWithTag("vialForm.draw").assertExists()
            onNodeWithText("Try again").assertDoesNotExist()
            if (fixedSample) {
                onNodeWithContentDescription("9.75 mg").assertExists()
                onNode(hasSetTextAction()).assertDoesNotExist()
                onNodeWithTag("vialForm.delete").assertDoesNotExist()
                onNodeWithText("Save vial").assertDoesNotExist()
                for (title in listOf("Left now", "Mixed", "Use by", "One dose", "Name")) {
                    onNodeWithText(title).assertHasNoClickAction()
                }
            } else {
                onNodeWithText("Left now").assertHasClickAction()
                onNodeWithTag("vialForm.delete").assertIsEnabled()
                onNodeWithText("No changes yet").assertIsNotEnabled()
            }
            onNodeWithContentDescription("Close").performClick()
            waitUntil(10_000) { onAllNodesWithTag("sheet.vial").fetchSemanticsNodes().isEmpty() }
        }
    }
}
