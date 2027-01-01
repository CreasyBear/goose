package com.noop.biohack.pk

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * JVM asset integrity and typed lookup. TSV parsing, clinical precedence and curves run in
 * `NoopCoreTests/CorePkTests.swift` and `:app` `CorePkTest.kt`.
 */
class DoseWikiCatalogParserTest {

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
    fun bundledTsvMatchesTheCc0ManifestAndRowCount() {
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
        assertEquals(423, tsvFile.readLines(Charsets.UTF_8).drop(1).size)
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
            qualitativeNotes = "Duration phase window (dose.wiki CC0) — not blood concentration.",
            aliases = setOf("---", "Nexus"),
        )
        val catalog = listOf(specWithPunctAlias)
        assertNull("Punctuation-only query '///' must not falsely match empty normalized alias", ClinicalCatalog.findByIdOrAlias(catalog, "///"))
        assertNull("Blank query must return null", ClinicalCatalog.findByIdOrAlias(catalog, "   "))
        assertEquals(specWithPunctAlias, ClinicalCatalog.findByIdOrAlias(catalog, "2c_b"))
        assertEquals(specWithPunctAlias, ClinicalCatalog.findByIdOrAlias(catalog, "nexus"))
        assertEquals(specWithPunctAlias, ClinicalCatalog.findByIdOrAlias(catalog, "2cb"))
        val named = specWithPunctAlias.copy(name = "Old display name")
        assertEquals(named, ClinicalCatalog.findByIdOrAlias(listOf(named), "old display name"))
        val exact = specWithPunctAlias.copy(id = "2cb")
        assertEquals(exact, ClinicalCatalog.findByIdOrAlias(catalog + exact, "2cb"))
    }
}
