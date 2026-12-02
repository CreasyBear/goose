package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Pure-JVM verification suite for the offline `dose.wiki` CC0 1.0 substance catalog,
 * Tier 1 clinical precedence merger, and [KineticModel.PhaseEnvelope] non-crossing curve evaluator.
 */
class DoseWikiCatalogParserTest {

    private val baseEpoch: Long = 1_760_000_000L

    private fun locateAssetsDir(): File {
        val candidates = listOf(
            File("../app/src/main/assets"),
            File("app/src/main/assets"),
            File("android/app/src/main/assets"),
            File("noop-android/android/app/src/main/assets"),
        )
        return requireNotNull(candidates.firstOrNull { File(it, "pk-dosewiki-cc0.tsv").isFile }) {
            "Unable to locate bundled pk-dosewiki-cc0.tsv asset (cwd=${File(".").absolutePath})"
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    @Test
    fun bundledTsvAndManifestParseCleanlyWithValidShaAndAtLeast50Cc0Compounds() {
        val assetsDir = locateAssetsDir()
        val tsvFile = File(assetsDir, "pk-dosewiki-cc0.tsv")
        val jsonFile = File(assetsDir, "pk-dosewiki-cc0.json")
        assertTrue("Expected pk-dosewiki-cc0.tsv to exist", tsvFile.isFile)
        assertTrue("Expected pk-dosewiki-cc0.json to exist", jsonFile.isFile)

        val tsvBytes = tsvFile.readBytes()
        val manifestText = jsonFile.readText(Charsets.UTF_8)
        assertTrue("Manifest must declare CC0 1.0 licence", manifestText.contains("\"licence\": \"CC0 1.0\""))
        assertTrue(
            "Manifest tableSha256 must match pk-dosewiki-cc0.tsv SHA-256",
            manifestText.contains("\"tableSha256\": \"${sha256Hex(tsvBytes)}\""),
        )

        val parsed = DoseWikiCatalogParser.parseTsv(tsvBytes.toString(Charsets.UTF_8))
        assertTrue("Expected >= 50 valid CC0 compounds, got ${parsed.size}", parsed.size >= 50)

        // Verify deterministic sorting by slug
        val slugs = parsed.map { it.id }
        assertEquals("Expected deterministic ascending slug order", slugs.sorted(), slugs)
        assertEquals("Expected unique slugs", slugs.toSet().size, slugs.size)

        // Verify every parsed compound strictly honors CC0 provenance & never fabricates half-life
        for (spec in parsed) {
            assertEquals(PkProvenanceTier.DOSEWIKI_CC0, spec.provenance.sourceTier)
            assertEquals("dose.wiki (CC0)", spec.provenance.sourceTier.label)
            assertTrue("${spec.id} must use PhaseEnvelope", spec.model is KineticModel.PhaseEnvelope)
            assertNull("${spec.id} must never fabricate plasma halfLifeHours", spec.halfLifeHours)
            assertNull("${spec.id} must never fabricate halfLifeRangeHours", spec.provenance.halfLifeRangeHours)
            assertEquals(DoseWikiCatalogParser.QUALITATIVE_NOTE, spec.qualitativeNotes)
            assertTrue("${spec.id} default dose must be > 0", spec.defaultDose.amount > 0.0)
            assertEquals(spec.unitFamily, spec.defaultDose.family)
        }

        // Personal plasma half-life override must be refused on PhaseEnvelope compounds
        val sample = parsed.first()
        assertThrows(IllegalArgumentException::class.java) {
            sample.withUserOverrideHalfLife(5.0)
        }
    }

    @Test
    fun tier1ClinicalCatalogAlwaysTakesPrecedenceOverBundledAndAdversarialDoseWikiEntries() {
        val assetsDir = locateAssetsDir()
        val bundled = DoseWikiCatalogParser.parseTsv(File(assetsDir, "pk-dosewiki-cc0.tsv").readText(Charsets.UTF_8))

        // Inject adversarial dose.wiki rows attempting to overwrite Tier 1 clinical compounds by ID & alias
        val adversarialTsv = """
            slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
            caffeine	Caffeine Fake	Coffee	Stimulant	ORAL	mg	100	10	20	10	20	60	120	60	120	180	300	0	0
            alcohol	Alcohol Fake	Ethanol	Depressant	ORAL	g	14	10	20	10	20	30	60	60	120	120	240	0	0
            semaglutide-sc	Semaglutide Fake	Ozempic|Wegovy	Peptide	SUBCUTANEOUS	mg	0.5	60	120	60	120	240	480	240	480	720	1440	0	0
            tirzepatide	Tirzepatide Fake	Mounjaro	Peptide	SUBCUTANEOUS	mg	2.5	60	120	60	120	240	480	240	480	720	1440	0	0
            l-theanine	L-Theanine Fake	Theanine	Nootropic	ORAL	mg	200	15	30	15	30	60	120	60	120	180	300	0	0
            melatonin	Melatonin Fake	Melatonin IR	Sedative	ORAL	mg	1	15	30	15	30	60	120	60	120	180	300	0	0
            nicotine	Nicotine Fake	Nicotine Pouch	Stimulant	BUCCAL	mg	4	2	5	5	10	15	30	15	30	45	90	0	0
            creatine	Creatine Fake	Creatine Monohydrate	Supplement	ORAL	g	5	15	30	0	0	0	0	0	0	120	240	0	0
        """.trimIndent()
        val adversarial = DoseWikiCatalogParser.parseTsv(adversarialTsv)
        assertEquals(8, adversarial.size)

        val merged = DoseWikiCatalogParser.mergeWithClinicalCatalog(
            clinical = PkCompoundCatalog.ALL,
            doseWiki = adversarial + bundled,
        )

        // All 20 Tier 1 clinical compounds must occupy the first 20 positions verbatim
        assertEquals(PkCompoundCatalog.ALL, merged.take(PkCompoundCatalog.ALL.size))
        assertTrue("Merged catalog should include >= 50 dose.wiki entries beyond Tier 1", merged.size >= PkCompoundCatalog.ALL.size + 50)

        val protectedKeys = listOf(
            "caffeine" to PkCompoundCatalog.CAFFEINE,
            "ethanol" to PkCompoundCatalog.ETHANOL,
            "alcohol" to PkCompoundCatalog.ETHANOL,
            "semaglutide_sc" to PkCompoundCatalog.SEMAGLUTIDE_SC,
            "ozempic" to PkCompoundCatalog.SEMAGLUTIDE_SC,
            "tirzepatide_sc" to PkCompoundCatalog.TIRZEPATIDE_SC,
            "mounjaro" to PkCompoundCatalog.TIRZEPATIDE_SC,
            "l_theanine" to PkCompoundCatalog.L_THEANINE,
            "melatonin_ir" to PkCompoundCatalog.MELATONIN_IR,
            "melatonin" to PkCompoundCatalog.MELATONIN_IR,
            "nicotine_buccal" to PkCompoundCatalog.NICOTINE_BUCCAL,
            "nicotine" to PkCompoundCatalog.NICOTINE_BUCCAL,
            "creatine_monohydrate" to PkCompoundCatalog.CREATINE_MONOHYDRATE,
            "vitamin_d3" to PkCompoundCatalog.VITAMIN_D3,
            "omega_3" to PkCompoundCatalog.OMEGA_3,
        )
        for ((query, expected) in protectedKeys) {
            val found = DoseWikiCatalogParser.findByIdOrAlias(merged, query)
            assertNotNull("Expected Tier 1 compound for '$query'", found)
            assertEquals("Tier 1 clinical compound must win for '$query'", expected, found)
            assertFalse(
                "Tier 1 compound '$query' must never downgrade to DOSEWIKI_CC0",
                found!!.provenance.sourceTier == PkProvenanceTier.DOSEWIKI_CC0,
            )
        }
    }

    @Test
    fun phaseEnvelopeProducesSmoothNonCrossingRibbonInUnitIntervalForSingleAndMultiDose() {
        val assetsDir = locateAssetsDir()
        val parsed = DoseWikiCatalogParser.parseTsv(File(assetsDir, "pk-dosewiki-cc0.tsv").readText(Charsets.UTF_8))
        val bySlug = parsed.associateBy { it.id }

        // Test three distinct upstream phase shapes: all-5 stages, missing come_up, and onset+total only
        val targetSpecs = listOfNotNull(
            bySlug["armodafinil"],
            bySlug["modafinil"],
            bySlug["piracetam"],
            bySlug["ketamine"],
        )
        assertTrue("Expected representative CC0 compounds to be present", targetSpecs.size >= 3)

        for (spec in targetSpecs) {
            val env = spec.model as KineticModel.PhaseEnvelope
            val singleDose = listOf(
                PkDoseInput(
                    id = "d1",
                    compoundId = spec.id,
                    quantity = spec.defaultDose,
                    takenAtEpochSec = baseEpoch,
                    route = spec.defaultRoute,
                ),
            )
            val spanSec = ((env.totalMaxMin + 120.0) * 60.0).toLong()
            val curve = PkEngine.evaluateCurve(
                compound = spec,
                doses = singleDose,
                startEpochSec = baseEpoch - 1_800L,
                endEpochSec = baseEpoch + spanSec,
                stepSec = 300L,
            ) as PkCurveResult.PhaseEnvelopeCurve

            assertEquals(PkCurveResult.PHASE_ENVELOPE_DISCLAIMER, curve.disclaimer)
            assertTrue("${spec.id} peak intensity should reach 1.0, got ${curve.peakIntensity}", curve.peakIntensity >= 0.99)
            assertNotNull(curve.onsetNominalEpochSec)
            assertNotNull(curve.peakStartNominalEpochSec)
            assertNotNull(curve.peakEndNominalEpochSec)
            assertNotNull(curve.offsetEndFastEpochSec)
            assertNotNull(curve.offsetEndNominalEpochSec)
            assertNotNull(curve.offsetEndSlowEpochSec)
            assertTrue(
                "${spec.id} offset end ordering failed: fast=${curve.offsetEndFastEpochSec}, nom=${curve.offsetEndNominalEpochSec}, slow=${curve.offsetEndSlowEpochSec}",
                curve.offsetEndFastEpochSec!! <= curve.offsetEndNominalEpochSec!! &&
                    curve.offsetEndNominalEpochSec!! <= curve.offsetEndSlowEpochSec!!,
            )

            // Before dose, intensity must be strictly 0.0
            val preDose = curve.points.first()
            assertEquals(0.0, preDose.centralCanonical, 1e-12)
            assertEquals(0.0, preDose.centralLowCanonical!!, 1e-12)
            assertEquals(0.0, preDose.centralHighCanonical!!, 1e-12)

            // After slow total end, intensity must return strictly to 0.0
            val postEnd = curve.points.last()
            assertEquals(0.0, postEnd.centralCanonical, 1e-12)
            assertEquals(0.0, postEnd.centralLowCanonical!!, 1e-12)
            assertEquals(0.0, postEnd.centralHighCanonical!!, 1e-12)

            var sawSpread = false
            for (pt in curve.points) {
                val low = pt.centralLowCanonical!!
                val nom = pt.centralCanonical
                val high = pt.centralHighCanonical!!
                assertTrue("${spec.id} low in [0, 1]: $low", low in 0.0..1.0)
                assertTrue("${spec.id} nom in [0, 1]: $nom", nom in 0.0..1.0)
                assertTrue("${spec.id} high in [0, 1]: $high", high in 0.0..1.0)
                assertTrue(
                    "${spec.id} non-crossing failed at ${pt.epochSec}: low=$low nom=$nom high=$high",
                    low <= nom + 1e-12 && nom <= high + 1e-12,
                )
                assertEquals("PhaseEnvelope has zero depot compartment", 0.0, pt.depotCanonical, 1e-12)
                if (high - low > 1e-3) sawSpread = true
            }
            if (env.totalMaxMin > env.totalMinMin) {
                assertTrue("${spec.id} expected positive fast/slow ribbon spread", sawSpread)
            }

            // Multi-dose overlapping superposition stays strictly bounded in [0.0, 1.0] and non-crossing
            val multiDoses = listOf(
                PkDoseInput("m1", spec.id, spec.defaultDose, baseEpoch, route = spec.defaultRoute),
                PkDoseInput(
                    "m2",
                    spec.id,
                    spec.defaultDose,
                    baseEpoch + ((env.totalMinMin * 0.4) * 60.0).toLong().coerceAtLeast(600L),
                    route = spec.defaultRoute,
                ),
            )
            val multiCurve = PkEngine.evaluateCurve(
                compound = spec,
                doses = multiDoses,
                startEpochSec = baseEpoch,
                endEpochSec = baseEpoch + spanSec + 7_200L,
                stepSec = 300L,
            ) as PkCurveResult.PhaseEnvelopeCurve
            for (pt in multiCurve.points) {
                val low = pt.centralLowCanonical!!
                val nom = pt.centralCanonical
                val high = pt.centralHighCanonical!!
                assertTrue("Multi-dose bounds [0, 1] violated", low in 0.0..1.0 && nom in 0.0..1.0 && high in 0.0..1.0)
                assertTrue("Multi-dose non-crossing violated", low <= nom + 1e-12 && nom <= high + 1e-12)
            }

            // Trial washout advice refuses to fabricate plasma washout hours
            val advice = PkEngine.adviseTrialProtocol(compoundId = spec.id, customSpec = spec)
            assertTrue(advice.isNonKinetic)
            assertNull(advice.exactWashoutHours)
            assertTrue(advice.recommendedWashoutDays >= 1)
        }
    }

    @Test
    fun bundledTsvHasZeroBannedTripSitPsychonautWikiOrProseLeakage() {
        val assetsDir = locateAssetsDir()
        val tsvLines = File(assetsDir, "pk-dosewiki-cc0.tsv").readLines(Charsets.UTF_8)
        assertTrue("Expected header + data rows", tsvLines.size > 50)

        val bannedPatterns = listOf(
            Regex("""tripsit""", RegexOption.IGNORE_CASE),
            Regex("""psychonautwiki""", RegexOption.IGNORE_CASE),
            Regex("""cc\s*by-sa""", RegexOption.IGNORE_CASE),
            Regex("""protestkit""", RegexOption.IGNORE_CASE),
            Regex("""https?://""", RegexOption.IGNORE_CASE),
            Regex("""\[cite:""", RegexOption.IGNORE_CASE),
            Regex("""medical\s+advice""", RegexOption.IGNORE_CASE),
            Regex("""dangerous\s+combination""", RegexOption.IGNORE_CASE),
            Regex("""synergistic|caution|unsafe|deadly""", RegexOption.IGNORE_CASE),
        )

        for ((idx, line) in tsvLines.drop(1).withIndex()) {
            val rowNum = idx + 2
            val cols = line.split('\t')
            assertEquals("Row $rowNum must have 19 tab-separated columns", 19, cols.size)
            for (rx in bannedPatterns) {
                assertFalse(
                    "Banned non-CC0 / prose pattern '${rx.pattern}' leaked in row $rowNum: $line",
                    rx.containsMatchIn(line),
                )
            }
            // Guard against accidental paragraph/sentence prose in name or class columns
            assertTrue("Row $rowNum name looks too long for structured identifier: ${cols[1]}", cols[1].length <= 64)
            assertTrue("Row $rowNum class looks too long for structured tags: ${cols[3]}", cols[3].length <= 120)
        }
    }

    @Test
    fun malformedTsvRowsAreSafelySkippedWithoutCrashing() {
        val badTsv = """
            slug	name	aliases	psychoactive_class	route	dose_unit	typical_dose	onset_min_min	onset_max_min	comeup_min_min	comeup_max_min	peak_min_min	peak_max_min	offset_min_min	offset_max_min	total_min_min	total_max_min	after_min_min	after_max_min
            broken-short	ShortRow
            bad-unit	Bad Unit		Stimulant	ORAL	seeds	5	10	20	0	0	0	0	0	0	60	120	0	0
            bad-order	Bad Order		Stimulant	ORAL	mg	10	60	30	0	0	0	0	0	0	120	180	0	0
            bad-zero-total	Zero Total		Stimulant	ORAL	mg	10	0	0	0	0	0	0	0	0	0	0	0	0
            valid-compound	Valid Compound	AliasA|AliasB	Nootropic	ORAL	mg	50	15	30	15	30	60	120	60	120	180	360	60	120
        """.trimIndent()

        val parsed = DoseWikiCatalogParser.parseTsv(badTsv)
        assertEquals(1, parsed.size)
        val item = parsed.single()
        assertEquals("valid-compound", item.id)
        assertEquals("Valid Compound", item.name)
        assertEquals(setOf("AliasA", "AliasB"), item.aliases)
        assertEquals(DoseQuantity(50.0, DoseUnit.MG), item.defaultDose)
    }

    @Test
    fun l1_zeroDurationFastPhaseMaintainsMonotonicEndAndPhaseTimestamps() {
        val cases = listOf(
            // Case 1: onsetMin == totalMin with non-zero comeup sub-stage
            KineticModel.PhaseEnvelope(
                onsetMinMin = 30.0,
                onsetMaxMin = 30.0,
                comeupMinMin = 15.0,
                comeupMaxMin = 15.0,
                peakMinMin = 0.0,
                peakMaxMin = 0.0,
                offsetMinMin = 0.0,
                offsetMaxMin = 0.0,
                totalMinMin = 30.0,
                totalMaxMin = 35.0,
            ),
            // Case 2: onsetMin == totalMin with zero sub-stages and tiny slow window
            KineticModel.PhaseEnvelope(
                onsetMinMin = 30.0,
                onsetMaxMin = 30.0,
                comeupMinMin = 0.0,
                comeupMaxMin = 0.0,
                peakMinMin = 0.0,
                peakMaxMin = 0.0,
                offsetMinMin = 0.0,
                offsetMaxMin = 0.0,
                totalMinMin = 30.0,
                totalMaxMin = 30.5,
            ),
        )

        for ((idx, env) in cases.withIndex()) {
            val spec = PkCompoundSpec(
                id = "edge_fast_zero_$idx",
                name = "Edge Fast Zero $idx",
                category = PkCompoundCategory.REFERENCE_CATALOG,
                defaultRoute = Route.ORAL,
                defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                unitFamily = UnitFamily.MASS,
                defaultDose = DoseQuantity(10.0, DoseUnit.MG),
                model = env,
                provenance = PkProvenance(
                    sourceTier = PkProvenanceTier.DOSEWIKI_CC0,
                    citation = "dose.wiki CC0 1.0 test fixture",
                ),
                qualitativeNotes = DoseWikiCatalogParser.QUALITATIVE_NOTE,
            )
            val curve = PkEngine.evaluateCurve(
                compound = spec,
                doses = listOf(PkDoseInput("d1", spec.id, spec.defaultDose, baseEpoch)),
                startEpochSec = baseEpoch,
                endEpochSec = baseEpoch + 3_600L,
                stepSec = 60L,
            ) as PkCurveResult.PhaseEnvelopeCurve

            assertNotNull(curve.onsetNominalEpochSec)
            assertNotNull(curve.peakStartNominalEpochSec)
            assertNotNull(curve.peakEndNominalEpochSec)
            assertNotNull(curve.offsetEndFastEpochSec)
            assertNotNull(curve.offsetEndNominalEpochSec)
            assertNotNull(curve.offsetEndSlowEpochSec)

            assertTrue(
                "Case $idx nominal phases must be monotonic: onset=${curve.onsetNominalEpochSec}, peakStart=${curve.peakStartNominalEpochSec}, peakEnd=${curve.peakEndNominalEpochSec}, end=${curve.offsetEndNominalEpochSec}",
                curve.onsetNominalEpochSec!! <= curve.peakStartNominalEpochSec!! &&
                    curve.peakStartNominalEpochSec!! <= curve.peakEndNominalEpochSec!! &&
                    curve.peakEndNominalEpochSec!! <= curve.offsetEndNominalEpochSec!!,
            )
            assertTrue(
                "Case $idx offset ends must be monotonic fast <= nom <= slow: fast=${curve.offsetEndFastEpochSec}, nom=${curve.offsetEndNominalEpochSec}, slow=${curve.offsetEndSlowEpochSec}",
                curve.offsetEndFastEpochSec!! <= curve.offsetEndNominalEpochSec!! &&
                    curve.offsetEndNominalEpochSec!! <= curve.offsetEndSlowEpochSec!!,
            )
            for (pt in curve.points) {
                val low = pt.centralLowCanonical!!
                val high = pt.centralHighCanonical!!
                assertTrue("Case $idx bounds [0,1]", low in 0.0..1.0 && pt.centralCanonical in 0.0..1.0 && high in 0.0..1.0)
                assertTrue("Case $idx non-crossing", low <= pt.centralCanonical + 1e-12 && pt.centralCanonical <= high + 1e-12)
            }
        }
    }

    @Test
    fun l2_punctuationOnlyQueryNeverMatchesEmptyNormalizedAlias() {
        val specWithPunctAlias = PkCompoundSpec(
            id = "2c-b",
            name = "2C-B",
            category = PkCompoundCategory.REFERENCE_CATALOG,
            defaultRoute = Route.ORAL,
            defaultFormulation = Formulation.IMMEDIATE_RELEASE,
            unitFamily = UnitFamily.MASS,
            defaultDose = DoseQuantity(15.0, DoseUnit.MG),
            model = KineticModel.PhaseEnvelope(15.0, 45.0, 30.0, 60.0, 120.0, 240.0, 60.0, 120.0, 240.0, 480.0),
            provenance = PkProvenance(PkProvenanceTier.DOSEWIKI_CC0, "dose.wiki CC0 1.0 test fixture"),
            qualitativeNotes = DoseWikiCatalogParser.QUALITATIVE_NOTE,
            aliases = setOf("---", "Nexus"),
        )
        val catalog = listOf(specWithPunctAlias)
        assertNull("Punctuation-only query '///' must not falsely match empty normalized alias", DoseWikiCatalogParser.findByIdOrAlias(catalog, "///"))
        assertNull("Blank query must return null", DoseWikiCatalogParser.findByIdOrAlias(catalog, "   "))
        assertEquals(specWithPunctAlias, DoseWikiCatalogParser.findByIdOrAlias(catalog, "2c_b"))
        assertEquals(specWithPunctAlias, DoseWikiCatalogParser.findByIdOrAlias(catalog, "nexus"))
    }
}
