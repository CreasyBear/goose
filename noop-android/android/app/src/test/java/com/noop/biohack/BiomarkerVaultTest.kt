package com.noop.biohack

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
    }
}
