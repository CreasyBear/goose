package com.noop.biohack

import android.app.Application
import android.net.Uri
import com.noop.biohack.BiomarkerCoreBridge.ImportStatus
import com.noop.biohack.BiomarkerCoreBridge.MirrorStatus
import com.noop.data.LabMarkerRow
import com.noop.data.MetricSeriesRow
import com.noop.data.StoreWhoopDao
import com.noop.data.ToolsAndMoreStore
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.GooseSessionClocks
import com.noop.ui.presenter.ToolsAndMorePresenter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.Instant

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BloodworkImportOutcomeTest {
    private val first = "date,marker,value,unit,lab\n2026-01-01,Ferritin,11,ng/mL,Fixture"
    private val both = "$first\n2026-01-02,Ferritin,12,ng/mL,Fixture"

    private class Vault(val data: BiohackStore = InMemoryBiohackStore(emitMutationSignal = false)) : BiohackStore by data {
        var writes = 0
        var refuseAt = 0
        var loseReplyAt = 0
        var loseReadback = false
        var cancelAt = 0
        var afterSave: () -> Unit = {}

        override fun saveBiomarkerPanel(panel: BiomarkerPanel) {
            writes++
            if (writes == cancelAt) throw CancellationException()
            if (writes == refuseAt) error("Refused")
            data.saveBiomarkerPanel(panel)
            afterSave()
            if (writes == loseReplyAt) error("Lost answer")
        }

        override fun listBiomarkerPanels(): List<BiomarkerPanel> {
            if (writes > 0 && loseReadback) error("Read unavailable")
            return data.listBiomarkerPanels()
        }
    }

    // Exercise the DAO's actual two-stage write with synthetic storage behind each stage.
    private class Lab : WhoopDao by StoreWhoopDao() {
        val raw = mutableMapOf<String, LabMarkerRow>()
        val cells = mutableMapOf<Pair<String, String>, MetricSeriesRow>()
        var writes = 0
        var chartWrites = 0
        var refuseRaw = false
        var failProjection = false
        var loseChartReadback = false

        override suspend fun upsertLabMarkers(rows: List<LabMarkerRow>) = super<WhoopDao>.upsertLabMarkers(rows)
        override suspend fun insertLabMarkersRaw(rows: List<LabMarkerRow>) {
            writes++
            if (refuseRaw) error("Raw write refused")
            rows.forEach { raw[it.id] = it }
        }

        override suspend fun labMarkersByKey(deviceId: String, markerKey: String) =
            raw.values.filter { it.deviceId == deviceId && it.markerKey == markerKey }

        override suspend fun labMarkersByCategory(deviceId: String, category: String) =
            raw.values.filter { it.deviceId == deviceId && it.category == category }

        override suspend fun reprojectCell(deviceId: String, markerKey: String, day: String) =
            super<WhoopDao>.reprojectCell(deviceId, markerKey, day)

        override suspend fun latestNumericForCell(deviceId: String, markerKey: String, day: String) =
            labMarkersByKey(deviceId, markerKey).filter { it.day == day }.maxByOrNull { it.takenAt }?.value

        override suspend fun upsertMetricSeries(rows: List<MetricSeriesRow>) {
            chartWrites++
            if (failProjection) error("Chart unavailable")
            rows.forEach { cells[it.key to it.day] = it }
        }

        override suspend fun deleteMetricSeriesPoint(deviceId: String, day: String, key: String) {
            error("Import should never delete a chart point")
        }

        override suspend fun metricSeries(deviceId: String, key: String, from: String, to: String): List<MetricSeriesRow> {
            if (writes > 0 && loseChartReadback) error("Chart read unavailable")
            return cells.values.filter { it.deviceId == deviceId && it.key == key && it.day in from..to }
        }
    }

    private val vault = Vault()
    private val lab = Lab()
    private val repo = WhoopRepository(lab)
    private suspend fun save(csv: String) = BiomarkerCoreBridge.importCsvUnified(csv, vault, repo)
    private fun feedback(outcome: BiomarkerCoreBridge.UnifiedImportOutcome) =
        ToolsAndMorePresenter.formatImportOutcome(JournalResult.Done(outcome))

    private val vendor = "Biomarker Name,Value,Status,Recorded On Date"
    private val glucose = "Glucose,80 mg/dL,Reported,1/15/26"

    private suspend fun assertBatchRefused(csv: String) {
        val panels = vault.listBiomarkerPanels().toList()
        val raw = lab.raw.toMap()
        val cells = lab.cells.toMap()
        val writes = Triple(vault.writes, lab.writes, lab.chartWrites)
        val result = save(csv)
        assertEquals(ImportStatus.REFUSED, result.status)
        assertEquals(MirrorStatus.CONFLICT, result.mirror)
        assertEquals(0, result.readingCount)
        assertEquals(0, result.rowsMirroredToCore)
        assertFalse(feedback(result).refresh)
        assertTrue(feedback(result).detail.contains(ToolsAndMorePresenter.BLOODWORK_CONFLICT))
        assertEquals(writes, Triple(vault.writes, lab.writes, lab.chartWrites))
        assertEquals(panels, vault.listBiomarkerPanels())
        assertEquals(raw, lab.raw)
        assertEquals(cells, lab.cells)
    }

    @Test fun vendorConflictsRefuseEveryRowInEitherOrderEvenWhenOneReadingIsAlreadyStored() = runBlocking {
        val extra = "Ferritin,11 ng/mL,Reported,1/14/26"
        val conflicts = listOf(
            glucose.replace("80", "95"),
            glucose.replace("mg/dL", "mmol/L"),
            glucose.replace("Reported", "Rechecked"),
        )
        for (other in conflicts) {
            assertBatchRefused("$vendor\n$extra\n$glucose\n$other")
            assertBatchRefused("$vendor\n$other\n$glucose\n$extra")
        }
        val repeated = "$vendor\n$glucose\n$glucose"
        assertEquals(1, save(repeated).readingCount)
        assertEquals("WHOOP: Reported", lab.raw.values.single().note)
        val writes = Triple(vault.writes, lab.writes, lab.chartWrites)
        assertEquals(1, save(repeated).unchangedReadings)
        assertEquals(writes, Triple(vault.writes, lab.writes, lab.chartWrites))
        for (other in conflicts) {
            assertBatchRefused("$vendor\n$extra\n$glucose\n$other")
            assertBatchRefused("$vendor\n$extra\n$other\n$glucose")
            assertBatchRefused("$vendor\n$extra\n$other")
        }
    }

    @Test fun genericOnlyAndVaultHeadersRejectConflictingAliasesUnitsAndBoundsBeforeWriting() = runBlocking {
        save(first)
        for (header in listOf("taken_at,test_name,reading,units", "date,marker,value,unit")) {
            val initial = "2026-01-15,Glucose,80,mg/dL"
            val otherDay = "2026-01-14,Ferritin,17,ng/mL"
            for (other in listOf(
                "2026-01-15,Blood Glucose,95,mg/dL",
                "15/01/2026,Glucose,95,mg/dL",
                "2026-01-15,Glucose,80,mmol/L",
                "2026-01-15,Glucose,<80,mg/dL",
                "2026-01-15T08:00:00Z,Glucose,95,mg/dL",
            )) {
                assertBatchRefused("$header\n$otherDay\n$initial\n$other")
                assertBatchRefused("$header\n$other\n$initial\n$otherDay")
            }
            assertBatchRefused("$header\n2026-01-15,BP,120/80,mmHg\n2026-01-15,SBP,125,mmHg")
            assertBatchRefused("$header\n$otherDay\n2026-01-15,Glucose,80 mg/dL,mmol/L")
        }
    }

    @Test fun repeatedGenericRowsAreCountedOnceAndOnlyMalformedRowsAreSkipped() = runBlocking {
        val csv = """
            date,marker,value,unit
            2026-01-15,Glucose,80,mg/dL
            2026-01-15,Blood Glucose,80,mg/dL
            2026-01-15,hs-CRP,<0.3,mg/L
            2026-01-15,hs-CRP,<0.3,mg/L
            2026-01-15,Blood Pressure,120/80,mmHg
            2026-01-15,Ferritin,?,ng/mL
        """.trimIndent()
        val result = save(csv)
        assertEquals(ImportStatus.PARTIAL, result.status)
        assertEquals(4, result.readingCount)
        assertEquals(4, lab.raw.size)
        assertEquals(1, result.skippedRows)
        assertEquals(4, save(csv).unchangedReadings)
        assertEquals(1, vault.writes)
        assertEquals(1, lab.writes)
    }

    @Test fun genericDrawsCompareByInstantAndReplayInEitherOrder() = runBlocking {
        val header = "taken_at,test_name,reading,units"
        val early = "2026-01-15T08:00:00Z,Glucose,80,mg/dL"
        val late = "2026-01-15T15:00:00Z,Glucose,95,mg/dL"
        assertBatchRefused("$header\n$early\n2026-01-15T09:00:00+01:00,Glucose,95,mg/dL")
        assertBatchRefused("$header\n$early\n$late".replace("Z,", ","))
        val saved = save("$header\n$late\n$early\n$early")
        assertEquals(ImportStatus.COMPLETE, saved.status)
        assertEquals(2, saved.readingCount)
        assertEquals(2, lab.raw.size)
        assertEquals(95.0, lab.cells.values.single().value, 0.0)
        assertEquals(2, save("$header\n$early\n$late").unchangedReadings)
        assertEquals(2, vault.writes)
        assertEquals(1, lab.writes)
    }

    @Test fun aVaultOnlyReadingStillBlocksAnIncompatibleUnit() = runBlocking {
        lab.refuseRaw = true
        assertEquals(ImportStatus.PARTIAL, save(first).status)
        assertTrue(lab.raw.isEmpty())
        lab.refuseRaw = false
        assertBatchRefused(both.replace("11,ng/mL", "11,mg/dL"))
    }

    @Test fun differentLabSpellingsCannotHideAConflictInTheSameStoredPanel() = runBlocking {
        assertBatchRefused("""
            date,marker,value,unit,lab
            2026-01-15,Glucose,80,mg/dL,Lab-A
            2026-01-15,Glucose,95,mmol/L,Lab A
        """.trimIndent())
    }

    @Test fun vendorDrawsRetainEachInstantAndItsOwnStatus() = runBlocking {
        val csv = """
            Biomarker Name,Value,Status,Recorded On Date
            Glucose,95 mg/dL,Second,2026-01-15T15:00:00Z
            Glucose,80 mg/dL,First,2026-01-15T10:00:00+02:00
        """.trimIndent()
        assertEquals(2, save(csv).readingCount)
        val rows = lab.raw.values.sortedBy { it.takenAt }
        assertEquals(listOf(80.0, 95.0), rows.map { it.value })
        assertEquals(listOf("WHOOP: First", "WHOOP: Second"), rows.map { it.note })
        assertEquals(Instant.parse("2026-01-15T08:00:00Z").epochSecond, rows.first().takenAt)
        assertEquals(2, save(csv).unchangedReadings)
        assertEquals(2, vault.writes)
        assertEquals(1, lab.writes)
    }

    @Test fun semicolonReportsKeepTheLabSourceAndCompareDecimalCommasBeforeProjection() = runBlocking {
        val report = "date;marker;value;unit\n2026-01-15;Glucose;5,2;mmol/L"
        assertBatchRefused("$report\n2026-01-15;Glucose;5,9;mmol/L")
        assertEquals(1, save(report).readingCount)
        assertEquals("lab-csv", lab.raw.values.single().source)
        assertEquals(5.2, lab.raw.values.single().value!!, 0.0)
    }

    @Test fun firstPanelRefusedHasNoSuccessCountOrMirror() = runBlocking {
        vault.refuseAt = 1
        val result = save(both)
        assertEquals(ImportStatus.REFUSED, result.status)
        assertEquals(0, result.readingCount)
        assertEquals(1, vault.writes)
        assertTrue(vault.listBiomarkerPanels().isEmpty())
        assertEquals(0, lab.writes)
        assertFalse(feedback(result).refresh)
    }

    @Test fun changedApoBRefusesWholeImportButExplicitCorrectionKeepsFerritin() = runBlocking {
        val original = "date,marker,value,unit,lab\n2026-11-01,ApoB,78,mg/dL,Local Lab"
        val corrected = original.replace(",78,", ",74,")
        save("$original\n2026-11-01,Ferritin,112,ng/mL,Local Lab")
        val before = vault.listBiomarkerPanels().single()
        val rows = lab.raw.toMap()
        val result = save("$corrected\n2026-10-01,Ferritin,120,ng/mL,Local Lab")
        assertEquals(ImportStatus.REFUSED, result.status)
        assertEquals(MirrorStatus.CONFLICT, result.mirror)
        assertTrue(feedback(result).detail.contains("could replace"))
        assertEquals(0, result.readingCount)
        assertEquals(1, vault.writes)
        assertEquals(1, lab.writes)
        assertEquals(before, vault.listBiomarkerPanels().single())
        assertEquals(rows, lab.raw)
        // Same control as mergeIntoExistingVaultPanelPreservesEarlierSameDayMarkersWhileStayingIdempotent.
        val replacement = BiomarkerCoreBridge.parseAnyBiomarkerCsv(corrected).panels.single().copy(panelId = before.panelId)
        val edited = BiomarkerCoreBridge.mergeIntoExistingVaultPanel(before, replacement)
        assertEquals(mapOf("apob" to 74.0, "ferritin" to 112.0), edited.readings.associate { it.markerKey to it.value })
    }

    @Test fun earlierRawOnlyOrEditedChartSourceBlocksBothWrites() = runBlocking {
        val proposed = BiomarkerCoreBridge.parseAnyBiomarkerCsv(first).labRows.single()
        val prior = proposed.copy(id = "other-id", value = 29.0)
        lab.raw[prior.id] = prior
        val result = save(both)
        assertEquals(ImportStatus.REFUSED, result.status)
        assertEquals(MirrorStatus.CONFLICT, result.mirror)
        assertEquals(0, vault.writes)
        assertEquals(0, lab.writes)
        assertEquals(prior, lab.raw.values.single())
    }

    @Test fun aDifferentReadingArrivingBetweenStoresSurvives() = runBlocking {
        val other = BiomarkerCoreBridge.parseAnyBiomarkerCsv(first).labRows.single().copy(value = 38.0)
        vault.afterSave = { lab.raw[other.id] = other }
        val result = save(first)
        assertEquals(ImportStatus.UNCONFIRMED, result.status)
        assertEquals(1, result.readingCount)
        assertEquals(0, lab.writes)
        assertEquals(other, lab.raw.values.single())
    }

    @Test fun repairingProjectionPreservesTheOriginalRawId() = runBlocking {
        val original = BiomarkerCoreBridge.parseAnyBiomarkerCsv(first).labRows.single().copy(id = "legacy")
        lab.raw[original.id] = original
        val result = save(first)
        assertEquals(ImportStatus.COMPLETE, result.status)
        assertEquals(0, result.rowsMirroredToCore)
        assertEquals(original, lab.raw.values.single())
        assertEquals(11.0, lab.cells.values.single().value, 0.0)
    }

    @Test fun dayOnlyPanelsKeepBothReadingsAndDiscloseTheSingleLastRowProjection() = runBlocking {
        val input = "$first\n2026-01-01,Ferritin,22,ng/mL,Other lab"
        val result = save(input)
        assertEquals(ImportStatus.PARTIAL, result.status)
        assertEquals(MirrorStatus.CONFLICT, result.mirror)
        assertEquals(2, result.readingCount)
        assertEquals(1, result.rowsMirroredToCore)
        assertEquals(22.0, lab.cells.values.single().value, 0.0)
        assertEquals(0, save(input).readingCount)
        assertEquals(1, lab.writes)
        assertEquals(2, vault.writes)
    }

    @Test fun twoExplicitInstantsPreserveBothRawDrawsAndProjectLatestEvenWhenFileOrderIsReversed() = runBlocking {
        val csv = """
            date,marker,value,unit,lab
            2026-01-01T15:00:00Z,Ferritin,15,ng/mL,Fixture
            2026-01-01T08:00:00Z,Ferritin,11,ng/mL,Fixture
        """.trimIndent()
        val saved = save(csv)
        assertEquals(ImportStatus.COMPLETE, saved.status)
        assertEquals(2, saved.readingCount)
        assertEquals(2, saved.rowsMirroredToCore)
        assertEquals(2, vault.listBiomarkerPanels().size)
        assertEquals(setOf(Instant.parse("2026-01-01T08:00:00Z").epochSecond,
            Instant.parse("2026-01-01T15:00:00Z").epochSecond), lab.raw.values.map { it.takenAt }.toSet())
        assertEquals(15.0, lab.cells.values.single().value, 0.0)
        assertEquals(2, BiomarkerCoreBridge.loadUnifiedSnapshot(vault, repo).totalUniqueReadings)
        val again = save(csv)
        assertEquals(MirrorStatus.CURRENT, again.mirror)
        assertEquals(2, again.unchangedReadings)
        assertEquals(0, again.readingCount)
        assertEquals(2, vault.writes)
        assertEquals(1, lab.writes)
    }

    @Test fun separateNamedPanelsShareNoInventedTimeAndNeverReplaceAnEarlierNoonRow() = runBlocking {
        save(first)
        val previous = lab.raw.values.single()
        val second = first.replace("Fixture", "Separate lab").replace(",11,", ",21,")
        val result = save(second)
        assertEquals(ImportStatus.PARTIAL, result.status)
        assertEquals(1, result.readingCount)
        assertEquals(MirrorStatus.CONFLICT, result.mirror)
        assertTrue(feedback(result).detail.contains("can show only one"))
        assertEquals(0, save(second).readingCount)
        assertEquals(2, vault.writes)
        assertEquals(1, lab.writes)
        assertEquals(previous, lab.raw.values.single())
        val snapshot = BiomarkerCoreBridge.loadUnifiedSnapshot(vault, repo)
        assertEquals(setOf(11.0, 21.0), snapshot.panels.flatMap { it.readings }.map { it.value }.toSet())
    }

    @Test fun ambiguousDrawCannotEraseTheDayOnlyObservation() = runBlocking {
        save(first)
        val timed = first.replace("2026-01-01", "2026-01-01T08:00:00Z")
        assertEquals(MirrorStatus.CONFLICT, save(timed).mirror)
        assertEquals(MirrorStatus.CONFLICT, save(first.replace(",11,", ",<11,")).mirror)
        assertEquals(1, vault.writes)
        assertEquals(1, lab.writes)
        assertEquals("", vault.listBiomarkerPanels().single().readings.single().qualifier)
    }

    @Test fun laterRefusalKeepsPreviousReadingAndReplayOnlySavesMissingPanel() = runBlocking {
        save(first.replace("Ferritin,11,ng/mL", "ApoB,72,mg/dL"))
        vault.refuseAt = 3
        val partial = save(both)
        assertEquals(ImportStatus.PARTIAL, partial.status)
        assertEquals(1, partial.panelsSavedToVault)
        assertEquals(1, partial.readingCount)
        assertEquals(MirrorStatus.NOT_ATTEMPTED, partial.mirror)
        assertEquals(1, lab.writes)
        assertTrue(feedback(partial).refresh)
        assertTrue(feedback(partial).detail.startsWith("Saved 1 reading."))
        assertEquals(setOf(72.0, 11.0), vault.listBiomarkerPanels().single().readings.map { it.value }.toSet())
        assertEquals(2, BiomarkerCoreBridge.loadUnifiedSnapshot(vault, repo).totalUniqueReadings)

        val resumed = save(both)
        assertEquals(ImportStatus.COMPLETE, resumed.status)
        assertEquals(1, resumed.unchangedReadings)
        assertEquals(1, resumed.readingCount)
        assertTrue(feedback(resumed).detail.contains("1 unchanged"))
        assertEquals(2, resumed.rowsMirroredToCore)
        val replay = save(both)
        assertEquals(MirrorStatus.CURRENT, replay.mirror)
        assertEquals(0, replay.panelsSavedToVault)
        assertEquals(0, replay.readingCount)
        assertEquals(0, replay.rowsMirroredToCore)
        assertEquals(2, replay.unchangedReadings)
        assertTrue(feedback(replay).detail.contains("already saved"))
        assertEquals(4, vault.writes)
        assertEquals(2, lab.writes)
        assertEquals(3, lab.raw.size)
        assertEquals(3, vault.listBiomarkerPanels().sumOf { it.readings.size })
    }

    @Test fun lostAnswerUsesPersistedEvidenceAndNeverRetries() = runBlocking {
        vault.loseReplyAt = 1
        val partial = save(both)
        assertEquals(ImportStatus.PARTIAL, partial.status)
        assertEquals(1, partial.readingCount)
        assertEquals(1, vault.writes)
        assertEquals(0, lab.writes)
    }

    @Test fun lostAnswerWithoutReadbackDoesNotClaimFailureOrSuccess() = runBlocking {
        vault.loseReplyAt = 1
        vault.loseReadback = true
        val result = save(both)
        assertEquals(ImportStatus.UNCONFIRMED, result.status)
        assertEquals(0, result.readingCount)
        assertEquals(1, vault.data.listBiomarkerPanels().size)
        assertEquals(1, vault.writes)
        assertEquals(0, lab.writes)
        assertTrue(feedback(result).refresh)
        assertFalse(feedback(result).detail.contains("Fixture"))
    }

    @Test fun rawRefusalAndOptionalMirrorHaveDifferentResults() = runBlocking {
        lab.refuseRaw = true
        val failed = save(first)
        assertEquals(ImportStatus.PARTIAL, failed.status)
        assertEquals(MirrorStatus.FAILED, failed.mirror)
        assertEquals(0, failed.rowsMirroredToCore)
        assertEquals(1, failed.readingCount)
        val optional = BiomarkerCoreBridge.persistImport(
            BiomarkerCoreBridge.parseAnyBiomarkerCsv(both).copy(labRows = emptyList()), vault, repo,
        )
        assertEquals(ImportStatus.COMPLETE, optional.status)
        assertEquals(MirrorStatus.NOT_NEEDED, optional.mirror)
        assertEquals(1, optional.readingCount)
        assertFalse(feedback(optional).detail.contains("Lab Book"))
        assertEquals(1, lab.writes)
    }

    @Test fun projectionFailureRetainsRawRowsAndExplicitReplayRepairsOnlyMissingWork() = runBlocking {
        lab.failProjection = true
        val failed = save(both)
        assertEquals(ImportStatus.PARTIAL, failed.status)
        assertEquals(MirrorStatus.PROJECTION_FAILED, failed.mirror)
        assertEquals(2, failed.rowsMirroredToCore)
        assertEquals(2, failed.readingCount)
        assertTrue(feedback(failed).detail.contains("charts"))
        assertEquals(2, lab.raw.size)
        assertTrue(lab.cells.isEmpty())
        assertEquals(1, lab.writes)
        lab.failProjection = false
        val repaired = save(both)
        assertEquals(ImportStatus.COMPLETE, repaired.status)
        assertEquals(0, repaired.rowsMirroredToCore)
        assertEquals(0, repaired.readingCount)
        assertEquals(2, lab.cells.size)
        assertEquals(MirrorStatus.CURRENT, save(both).mirror)
        assertEquals(2, lab.raw.size)
        assertEquals(2, lab.writes)
        assertEquals(2, vault.writes)
    }

    @Test fun unreadableProjectionDoesNotEraseConfirmedRawCount() = runBlocking {
        lab.loseChartReadback = true
        val result = save(first)
        assertEquals(ImportStatus.UNCONFIRMED, result.status)
        assertEquals(MirrorStatus.UNCONFIRMED, result.mirror)
        assertEquals(1, result.rowsMirroredToCore)
        assertEquals(1, result.readingCount)
        assertTrue(feedback(result).detail.contains("Confirmed 1 Lab Book row"))
        assertEquals(1, lab.writes)
        // Still unable to inspect the chart on explicit re-import. Do not blindly repeat the upsert.
        assertEquals(ImportStatus.REFUSED, save(first).status)
        assertEquals(1, lab.writes)
        assertEquals(1, vault.writes)
    }

    @Test fun emptyAndNonLabFilesLeaveStoredReadingsAlone() = runBlocking {
        save(first)
        val before = vault.listBiomarkerPanels()
        for (input in listOf("", "date,marker,value", "date,name,amount\n2026-01-01,Groceries,10", "wrong")) {
            val result = save(input)
            assertEquals(ImportStatus.REFUSED, result.status)
            assertTrue(result.invalidInput)
            assertTrue(feedback(result).detail.contains("No lab readings"))
        }
        assertEquals(before, vault.listBiomarkerPanels())
        assertEquals(1, vault.writes)
        assertEquals(1, lab.writes)
    }

    @Test fun qualifiedReadingSurvivesAndOnlyMalformedRowIsSkipped() = runBlocking {
        val result = save("$first\n2026-01-02,hs-CRP,<0.3,mg/L,Fixture\n2026-01-03,Ferritin,?,ng/mL,Fixture")
        assertEquals(ImportStatus.PARTIAL, result.status)
        assertEquals(2, result.readingCount)
        assertEquals(1, result.skippedRows)
        assertTrue(feedback(result).detail.contains("Skipped 1 row"))
        assertEquals("<", vault.listBiomarkerPanels().single { it.date == "2026-01-02" }.readings.single().qualifier)
    }

    @Test fun vendorNotMeasuredIsSeparateFromBadInput() = runBlocking {
        val result = save("""
            "Biomarker Name","Value","Status","Recorded On Date"
            "Ferritin","112 ng/mL","Optimal","10/15/26"
            "Vitamin D","--","No Data Available","--"
        """.trimIndent())
        assertEquals(ImportStatus.COMPLETE, result.status)
        assertEquals(1, result.readingCount)
        assertEquals(0, result.skippedRows)
        assertEquals(1, result.notMeasuredRows)
        assertTrue(feedback(result).detail.contains("1 not measured"))
    }

    @Test fun cancellationAfterFirstSaveStopsBeforeMirror() = runBlocking {
        vault.cancelAt = 2
        try {
            save(both)
            fail("Cancellation was swallowed")
        } catch (_: CancellationException) {
            assertEquals(1, vault.listBiomarkerPanels().size)
            assertEquals(0, lab.writes)
        }
    }

    @Test fun fileAndPasteRefuseTheSameBatchBeforeOpeningTheVault() = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        val csv = "$vendor\n$glucose\nGlucose,95 mg/dL,Reported,1/15/26\nFerritin,?,Reported,1/15/26\nB12,--,--,--"
        val file = app.cacheDir.resolve("synthetic-ambiguous-bloodwork.csv")
        file.writeText(csv)
        try {
            val preview = BiomarkerCoreBridge.parseForImport(csv)
            assertTrue(preview.hasConflicts)
            val (document, tooLarge) = ToolsAndMoreStore.importBloodworkCsvUri(app, repo, Uri.fromFile(file))
            val paste = ToolsAndMoreStore.importBloodworkCsvText(app, repo, csv)
            assertFalse(tooLarge)
            assertEquals(BiomarkerCoreBridge.refusal(preview), paste.orNull())
            assertEquals(paste.orNull(), document?.orNull())
            assertEquals(1, paste.orNull()?.skippedRows)
            assertEquals(1, paste.orNull()?.notMeasuredRows)
            assertTrue(ToolsAndMorePresenter.formatImportOutcome(paste).detail.contains(ToolsAndMorePresenter.BLOODWORK_CONFLICT))
            assertEquals(0, lab.writes)
            assertEquals(0, lab.chartWrites)
        } finally {
            file.delete()
        }
    }

    @Test fun fileAndPasteShareOutcomeAndRejectStaleOrSampleRequests() = runBlocking {
        val app: Application = RuntimeEnvironment.getApplication()
        val file = app.cacheDir.resolve("synthetic-bloodwork.csv")
        file.writeText(first)
        val uri = Uri.fromFile(file)
        FakeCoreBiohackSeam.install()
        try {
            withContext(GooseSessionClocks.element(GooseSessionClocks.fixed(Instant.EPOCH, isSample = true))) {
                assertTrue(ToolsAndMorePresenter.bloodworkInSample(app))
                assertEquals(ImportStatus.REFUSED, save(first).status)
                assertEquals(JournalResult.Shut, ToolsAndMoreStore.importBloodworkCsvUri(app, repo, uri).first)
                assertEquals(JournalResult.Shut, ToolsAndMoreStore.importBloodworkCsvText(app, repo, first))
            }
            assertEquals(JournalResult.Shut, ToolsAndMoreStore.importBloodworkCsvText(app, repo, first, 88L))
            assertEquals(JournalResult.Shut, ToolsAndMoreStore.importBloodworkCsvUri(app, repo, uri, 88L).first)
            assertEquals(0, vault.writes)
            assertEquals(0, lab.writes)
            lab.failProjection = true
            val (fileResult, tooLarge) = ToolsAndMoreStore.importBloodworkCsvUri(app, repo, uri)
            assertFalse(tooLarge)
            assertEquals(MirrorStatus.PROJECTION_FAILED, fileResult?.orNull()?.mirror)
            assertEquals(1, fileResult?.orNull()?.readingCount)
            val pasted = ToolsAndMoreStore.importBloodworkCsvText(app, repo, first)
            assertEquals(ImportStatus.PARTIAL, ToolsAndMorePresenter.formatImportOutcome(pasted).status)
            assertEquals(0, pasted.orNull()?.readingCount)
            assertEquals(1, pasted.orNull()?.unchangedReadings)
            assertEquals(1, lab.raw.size)
        } finally {
            BiohackStoreProvider.startOver()
            FakeCoreBiohackSeam.uninstall()
            file.delete()
        }
    }
}
