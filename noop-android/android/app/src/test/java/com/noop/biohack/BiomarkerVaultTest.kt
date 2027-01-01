package com.noop.biohack

import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.core.CoreBiohack
import com.noop.ui.biohack.createDoseEventForSpec
import java.io.File
import java.time.ZoneOffset
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BiomarkerVaultTest {

    @Test
    fun csvParserNormalizesAliasesQualifiersAndComputesLongitudinalDeltas() {
        val csv = """
            # Synthetic bloodwork export (zero personal data)
            drawn_date,biomarker,result,units,lab
            2026-03-10,"Apolipoprotein B",112,mg/dL,"Lab Alpha, West"
            2026-03-10,hsCRP,1.8,mg/L,Lab Alpha
            2026-03-10,Ferritin,55,ng/mL,Lab Alpha
            2026-03-10,25-OH Vitamin D,26,ng/mL,Lab Alpha
            2026-03-10,Free T,140,pg/mL,Lab Alpha
            2026-03-10,A1c,5.4,%,Lab Alpha
            2026-03-10,Omega-3,5.5,%,Lab Alpha
            2026-03-10,AM Cortisol,14.2,ug/dL,Lab Alpha
            2026-09-15,ApoB,74,mg/dL,Lab Beta
            2026-09-15,hs-CRP,<0.4,mg/L,Lab Beta
            2026-09-15,Ferritin,110,ng/mL,Lab Beta
            2026-09-15,Vitamin D,62,ng/mL,Lab Beta
            2026-09-15,Free Testosterone,175,pg/mL,Lab Beta
            2026-09-15,HbA1c,4.9,%,Lab Beta
            2026-09-15,Omega-3 Index,9.8,%,Lab Beta
            2026-09-15,Cortisol,13.0,ug/dL,Lab Beta
        """.trimIndent()

        val panels = BiomarkerVault.parseCsv(csv)
        assertEquals(3, panels.size) // 2 distinct lab strings on 2026-03-10 + 1 on 2026-09-15

        val deltas = BiomarkerVault.computeLongitudinalDeltas(panels).associateBy { it.markerKey }
        assertEquals(8, deltas.size)

        // ApoB improved from 112 (STANDARD) to 74 (OPTIMAL): -38 mg/dL
        val apob = deltas["apob"]!!
        assertEquals(74.0, apob.latestValue, 1e-6)
        assertEquals(BiomarkerBand.OPTIMAL, apob.latestBand)
        assertEquals(-38.0, apob.absoluteDelta!!, 1e-6)
        assertTrue(apob.percentDelta!! < -30.0)

        // hs-CRP parsed "<0.4" cleanly -> OPTIMAL
        val crp = deltas["hs_crp"]!!
        assertEquals(0.4, crp.latestValue, 1e-6)
        assertEquals(BiomarkerBand.OPTIMAL, crp.latestBand)
        assertEquals(-1.4, crp.absoluteDelta!!, 1e-6)

        // Vitamin D climbed from 26 (OUT_OF_RANGE) to 62 (OPTIMAL)
        assertEquals(BiomarkerBand.OUT_OF_RANGE, BiomarkerVault.classify("vitamin_d", 26.0))
        val vitD = deltas["vitamin_d"]!!
        assertEquals(BiomarkerBand.OPTIMAL, vitD.latestBand)
        assertEquals(36.0, vitD.absoluteDelta!!, 1e-6)

        // Verify remaining bands
        assertEquals(BiomarkerBand.STANDARD, BiomarkerVault.classify("ferritin", 55.0))
        assertEquals(BiomarkerBand.OPTIMAL, BiomarkerVault.classify("ferritin", 110.0))
        assertEquals(BiomarkerBand.OUT_OF_RANGE, BiomarkerVault.classify("hba1c", 6.1))
        assertEquals(BiomarkerBand.OPTIMAL, BiomarkerVault.classify("omega_3", 9.8))
        assertEquals(BiomarkerBand.OPTIMAL, BiomarkerVault.classify("cortisol", 13.0))
        assertEquals(BiomarkerBand.OPTIMAL, BiomarkerVault.classify("free_t", 175.0))
    }

    @Test
    fun biohackJsonCodecRoundTripsAllDomainModels() {
        val stack = StackCompound("mg", "Mg L-Threonate", 144.0, 6.0, "Pre-bed")
        assertEquals(stack, BiohackJsonCodec.decodeStack(BiohackJsonCodec.encodeStack(stack)))

        val dose = DoseEvent("d1", "caffeine", "Caffeine", 100.0, 1_700_000_000L, 5.5)
        assertEquals(dose, BiohackJsonCodec.decodeDose(BiohackJsonCodec.encodeDose(dose)))

        val meta = MetabolicDayLog(
            date = "2026-11-01",
            lastMealEpochSec = 1_700_010_000L,
            bedtimeEpochSec = 1_700_022_000L,
            alcoholUnits = 0.0,
            electrolytesMg = 1000.0,
            rhrNadirOffsetHours = 3.1,
            confounders = setOf(ConfounderType.EXTREME_STRAIN),
        )
        assertEquals(meta, BiohackJsonCodec.decodeMetabolic(BiohackJsonCodec.encodeMetabolic(meta)))

        val panel = BiomarkerPanel(
            panelId = "p1",
            date = "2026-11-01",
            labName = "Local Lab",
            readings = listOf(BiomarkerReading("apob", "ApoB", 78.0, "mg/dL", "2026-11-01", "Local Lab")),
        )
        assertEquals(panel, BiohackJsonCodec.decodePanel(BiohackJsonCodec.encodePanel(panel)))

        val trial = Nof1ProtocolEngine.createFrozenTrial(
            trialId = "T-900",
            hypothesisId = "H-900",
            hypothesisStatement = "Test",
            competingHypothesis = "Null",
            compound = "Creatine",
            doseMg = 5000.0,
            timingRule = "AM",
            primaryMetric = PrimaryMetric.RECOVERY_PCT,
            expectedDirection = EffectDirection.INCREASE,
            frozenAtEpochSec = 1_700_000_000L,
        )
        val decodedTrial = BiohackJsonCodec.decodeTrial(BiohackJsonCodec.encodeTrial(trial))
        assertEquals(trial, decodedTrial)
        assertNotNull(decodedTrial.protocol.trialId)
        val inMicrograms = trial.copy(protocol = trial.protocol.copy(doseMg = 250.0, doseUnit = com.noop.biohack.pk.DoseUnit.MCG))
        assertEquals(inMicrograms, BiohackJsonCodec.decodeTrial(BiohackJsonCodec.encodeTrial(inMicrograms)))
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34], manifest = org.robolectric.annotation.Config.NONE)
class SupplyWriteContractTest {
    private val spec = ClinicalCatalog.CAFFEINE

    @Test
    fun unmeasuredVolumeCannotDebitMassAndHistoryRemainsReadable() {
        val history = PkInventoryItem(spec.id, "mL", 7.0)
        assertEquals(history, BiohackJsonCodec.decodeInventory(BiohackJsonCodec.encodeInventory(history)))
        val old = DoseEvent("old", spec.id, spec.name, 0.0, 1797705000, 5.5, 1.0, DoseUnit.ML)
        assertEquals(old, BiohackJsonCodec.decodeDose(BiohackJsonCodec.encodeDose(old)))
        val db = File.createTempFile("supply", ".sqlite")
        val previous = CoreBiohack.callSeam
        val writes = mutableListOf<String>()
        try {
            CoreBiohack.callSeam = { op, args ->
                if (op == CoreBiohack.DOSE_UNITS) {
                    if (JSONObject(args).getString("lotId") == "mixed") """{"units":["MG","ML"],"ownUnit":"MG"}"""
                    else """{"units":["MG"],"ownUnit":"MG"}"""
                } else {
                    if (op.endsWith("Write")) writes.add(JSONObject(args).getString("op"))
                    """{"ok":true,"changed":true,"journalRevision":1}"""
                }
            }
            CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, db.path, ZoneOffset.UTC, 1)).use { store ->
                assertThrows(IllegalArgumentException::class.java) { store.upsertInventory(history) }
                assertThrows(IllegalArgumentException::class.java) { store.logDose(old) }
                assertThrows(IllegalArgumentException::class.java) { store.updateDose(old) }
                assertTrue(writes.isEmpty())
                store.upsertInventory(history.copy(unitLabel = "mg"))
                store.logDose(old.copy(doseAmount = 125.0, doseUnit = DoseUnit.MCG, doseMg = 0.125))
                val draw = createDoseEventForSpec("draw", spec, DoseQuantity(0.25, DoseUnit.ML), 1797705000,
                    lotId = "mixed", concentrationMgPerMl = 4.0)
                assertThrows(IllegalArgumentException::class.java) { store.updateDose(draw.copy(lotId = "unmixed")) }
                assertThrows(IllegalArgumentException::class.java) { store.logDose(draw.copy(doseMg = 0.0)) }
                store.updateDose(draw)
                assertEquals(listOf("upsertInventory", "logDose", "updateDose"), writes)
            }
        } finally {
            CoreBiohack.callSeam = previous
            db.delete()
        }
    }

    @Test
    fun aDrawRequiresItsOwnStrengthAndUnknownIsExplicit() {
        val volume = DoseQuantity(0.25, DoseUnit.ML)
        for (strength in listOf(null, 0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) {
                createDoseEventForSpec("draw", spec, volume, 1797705000, concentrationMgPerMl = strength, lotId = "v")
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            createDoseEventForSpec("draw", spec, volume, 1797705000, concentrationMgPerMl = 4.0)
        }
        val draw = createDoseEventForSpec("draw", spec, volume, 1797705000, concentrationMgPerMl = 4.0, lotId = "v")
        assertEquals(1.0, draw.heldMg!!, 0.0)
        assertEquals(0.25, draw.doseAmount, 0.0)
        assertEquals(DoseUnit.ML, draw.doseUnit)
        val unknown = createDoseEventForSpec("unknown", spec, volume, 1797705000, doseUnknown = true)
        assertTrue(unknown.doseUnknown)
        assertEquals(0.0, unknown.doseMg, 0.0)
        assertThrows(IllegalArgumentException::class.java) {
            createDoseEventForSpec("zero", spec, DoseQuantity(0.0, DoseUnit.MG), 1797705000)
        }
    }

    @Test
    fun restoredAppleTrialAndEvidenceKeepTheirMicrogramsAfterAndroidSave() {
        // The paired Swift archive test can supply the actual post-restore JNI payloads.
        val transfer = System.getenv("GOOSE_MCG_TRANSFER")?.let { JSONObject(File(it).readText()) }
        val restored = transfer?.getString("trial") ?: """
            {"protocol":{"trialId":"mcg","hypothesisId":"h","compound":"caffeine","doseUnit":"MCG","doseMg":112.5,
             "primaryMetric":"HRV_MS","expectedDirection":"INCREASE","baselineDaysRequired":14,"activeDaysRequired":14,
             "washoutDays":7,"minAdherencePct":80,"maxConfounderOverlapPct":25,"frozenAtEpochSec":1797705000},
             "state":"INCONCLUSIVE","evidence":{"evidenceId":"e","trialId":"mcg","hypothesisId":"h","compound":"caffeine",
             "doseUnit":"MCG","doseMg":112.5,"primaryMetric":"HRV_MS","expectedDirection":"INCREASE","verdict":"INCONCLUSIVE",
             "effect":{"metric":"HRV_MS","pointEstimate":1,"ciLower95":-1,"ciUpper95":3,"baselineMeanResidual":0,
             "activeMeanResidual":1,"baselineCount":14,"activeCount":14,"blockLengthDays":2,"bootstrapIterations":1000,
             "practicalThreshold":2},"adherencePct":100,"confounderOverlapPct":0,"washoutCleanDays":7,"auditedAtEpochSec":1797705000}}
        """.trimIndent()
        val trial = BiohackJsonCodec.decodeTrial(restored)
        val evidence = transfer?.getString("evidence")?.let(BiohackJsonCodec::decodeEvidence) ?: requireNotNull(trial.evidence)
        assertEquals(evidence, trial.evidence)
        assertEquals(DoseUnit.MCG, trial.protocol.doseUnit)
        assertEquals(112.5, trial.protocol.doseMg, 0.0)
        val db = File.createTempFile("trial", ".sqlite")
        val previous = CoreBiohack.callSeam
        val saved = mutableMapOf<String, String>()
        try {
            CoreBiohack.callSeam = { op, args ->
                if (op == "biohack.trialWrite") {
                    val request = JSONObject(args)
                    saved[request.getString("op")] = request.getString("payloadJson")
                }
                """{"ok":true,"changed":true,"journalRevision":1}"""
            }
            CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, db.path, ZoneOffset.UTC, 1)).use {
                it.saveTrial(trial)
                it.saveEvidence(evidence)
            }
        } finally {
            CoreBiohack.callSeam = previous
            db.delete()
        }
        val again = BiohackJsonCodec.decodeTrial(saved.getValue("saveTrial"))
        assertEquals(DoseUnit.MCG, again.protocol.doseUnit)
        assertEquals(112.5, again.protocol.doseMg, 0.0)
        for (entry in listOf(requireNotNull(again.evidence), BiohackJsonCodec.decodeEvidence(saved.getValue("saveEvidence")))) {
            assertEquals(DoseUnit.MCG, entry.doseUnit)
            assertEquals(112.5, entry.doseMg, 0.0)
        }
    }
}
