package com.noop.ui.presenter

import androidx.lifecycle.ViewModelProvider
import com.noop.TestBleApplication
import com.noop.biohack.BiohackJsonCodec
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.BiomarkerCoreBridge.ImportStatus
import com.noop.biohack.BiomarkerPanel
import com.noop.biohack.BiomarkerReading
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.JournalResult
import com.noop.core.CoreBiohack
import com.noop.data.GoldenFixtureBoot
import com.noop.domain.GooseSessionClocks
import com.noop.sample.SampleContext
import com.noop.ui.AppViewModel
import com.noop.ui.ViewModelStoreRule
import com.noop.ui.today.TodayAnswer
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = SampleBloodMarkersTest.Host::class)
class SampleBloodMarkersTest {
    // Route just the synthetic process's databases, without starting a second process.
    class Host : TestBleApplication() {
        override fun getDatabasePath(name: String): File = if (isSampleProcess) {
            SampleContext.of(baseContext).getDatabasePath(name)
        } else super.getDatabasePath(name)
    }

    @get:Rule val models = ViewModelStoreRule()
    private val day = LocalDate.of(2026, 12, 22)
    private val zone = ZoneId.of("Australia/Perth")
    private val clock = GooseSessionClocks.fixed(day.atTime(21, 0).atZone(zone).toInstant(), zone, isSample = true)
    private val panels = listOf(60.0, 70.0, 80.0, 100.0).mapIndexed { index, value ->
        val date = day.minusDays(4).minusWeeks((3L - index) * 4).toString()
        BiomarkerPanel("panel-$index", date, "Sample panel", listOf(
            BiomarkerReading("ferritin", "Ferritin", value, "ng/mL", date, "Sample panel"),
        ))
    }

    private fun fixture(checks: suspend (Host, AppViewModel) -> Unit) = runBlocking(GooseSessionClocks.element(clock)) {
        val app = RuntimeEnvironment.getApplication() as Host
        val vm = ViewModelProvider(models.newStore(), ViewModelProvider.AndroidViewModelFactory(app))[AppViewModel::class.java]
        val original = GoldenFixtureBoot.processNameOverride
        val ordinary = CoreBiohack.defaultDbPath(app)
        FakeCoreBiohackSeam.install()
        try {
            GoldenFixtureBoot.processNameOverride = app.packageName + SampleContext.PROCESS_SUFFIX
            val isolated = CoreBiohack.defaultDbPath(app)
            assertNotEquals(ordinary, isolated)
            val core = checkNotNull(CoreBiohack.callSeam)
            CoreBiohack.callSeam = { op, args ->
                if (op == "biohack.biomarkerRead") {
                    check(JSONObject(args).getString("dbPath") == isolated)
                    reply()
                } else core(op, args)
            }
            checks(app, vm)
        } finally {
            GoldenFixtureBoot.processNameOverride = original
            BiohackStoreProvider.startOver()
            FakeCoreBiohackSeam.uninstall()
        }
    }

    private var reply: () -> String? = {
        JSONObject().put("journalRevision", 1L)
            .put("payloadsJson", JSONArray(panels.map(BiohackJsonCodec::encodePanel))).toString()
    }

    @Test fun storedSampleDrivesMoreAndAllFourDrawsButRefusesImport() = fixture { app, vm ->
        val snapshot = checkNotNull(ToolsAndMorePresenter.loadBloodworkSnapshot(app, vm, day).orNull())
        assertEquals(panels, snapshot.panels.sortedBy { it.date })
        assertEquals(TodayAnswer.Known(day.minusDays(4)), ToolsAndMorePresenter.loadMore(app, vm, day).lastDraw)
        assertEquals(ImportStatus.REFUSED, ToolsAndMorePresenter.importBloodworkCsvText(app, vm, "synthetic").status)
    }

    @Test fun emptyFailedAndReplacedSampleNeverSubstituteOtherPanels() = fixture { app, vm ->
        val success = reply
        reply = { """{"journalRevision":1,"payloadsJson":[]}""" }
        assertEquals(0, ToolsAndMorePresenter.loadBloodworkSnapshot(app, vm, day).orNull()?.panels?.size)
        reply = { null }
        assertNull(ToolsAndMorePresenter.loadBloodworkSnapshot(app, vm, day).orNull())
        assertEquals(TodayAnswer.Failed, ToolsAndMorePresenter.loadMore(app, vm, day).lastDraw)
        reply = {
            app.writerAdmission.publishStoreGeneration(app.writerAdmission.currentGeneration() + 1)
            success()
        }
        assertEquals(JournalResult.Shut, ToolsAndMorePresenter.loadBloodworkSnapshot(app, vm, day))
    }

    @Test fun inMemorySampleNeverAsksForStoredDraws() = fixture { app, vm ->
        GoldenFixtureBoot.processNameOverride = app.packageName
        var reads = 0
        reply = { reads++; null }
        app.writerAdmission.enterSampleMode(day)
        try {
            val data = checkNotNull(ToolsAndMorePresenter.loadBloodworkSnapshot(app, vm, day).orNull())
            assertEquals(2, data.panels.flatMap { it.readings }.count { it.markerKey == "ferritin" })
            assertEquals(ImportStatus.REFUSED, ToolsAndMorePresenter.importBloodworkCsvText(app, vm, "synthetic").status)
            assertEquals(0, reads)
        } finally {
            app.writerAdmission.exitSampleMode()
        }
    }
}
