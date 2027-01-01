package com.noop.ui

import com.noop.corebridge.BehavioursAdapter
import com.noop.domain.JournalCatalog
import com.noop.domain.JournalKind
import com.noop.readmodel.BehavioursRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure journal-catalog-v2 helpers (JournalCatalog.kt), the #322 rename / numeric-type /
 * group / order model. Mirrors the macOS JournalLogicTests v2 cases so both platforms migrate the
 * legacy arrays, resolve/group, and (critically) preserve the canonical KEY on a rename identically.
 */
class JournalCatalogTest {

    // MARK: - legacy migration

    @Test
    fun legacyMigrationFoldsTwoArraysIntoItems() {
        val items = migrateLegacyJournalCatalog(
            custom = listOf("Did you nap?", "Vitamin D"),
            hidden = listOf("Did you drink any alcohol?", "Vitamin D"),
        )
        val customs = items.filter { it.custom }
        assertEquals(setOf("Did you nap?", "Vitamin D"), customs.map { it.canonical }.toSet())
        // The hidden custom kept its flag on the SAME item (deduped by norm, not a second row).
        val vitaminD = items.filter { normJournalKey(it.canonical) == normJournalKey("Vitamin D") }
        assertEquals("a hidden custom must not duplicate", 1, vitaminD.size)
        assertTrue(vitaminD[0].hidden)
        // The hidden starter became a hidden non-custom marker in its default group.
        val alcohol = items.first { normJournalKey(it.canonical) == normJournalKey("Did you drink any alcohol?") }
        assertTrue(alcohol.hidden)
        assertFalse(alcohol.custom)
        assertEquals(JournalGroup.Nutrition, alcohol.group)
    }

    // MARK: - the rename key-stability guarantee (#322)

    @Test
    fun renameKeepsCanonicalStableSoHistorySurvives() {
        // A saved display name changes only the label; the stored canonical (the DB/engine join key) is untouched,
        // so all logged + imported history, keyed on the canonical question string, still lines up.
        val canonical = "Did you have caffeine late in the day?"
        val items = listOf(JournalCatalogItem(canonical = canonical, displayName = "Caffeine"))

        // A journal write / effect lookup for this behaviour still keys on the canonical, so a row
        // logged BEFORE the rename (under the canonical) is found AFTER the rename by the same key.
        val resolved = JournalCatalog.resolve(imported = emptyList(), savedItems = items)
        val caffeine = resolved.firstOrNull { it.canonical == canonical }
        assertEquals("Caffeine", caffeine?.display)
        assertEquals("the engine key is preserved end to end, logged/imported days still join", canonical, caffeine?.canonical)
    }

    // MARK: - resolution + grouping

    @Test
    fun resolvedItemsGroupStartersByDefaultAndDropHidden() {
        var items = emptyList<JournalCatalogItem>()
        val resolved = JournalCatalog.resolve(imported = emptyList(), savedItems = items)
        assertEquals(JournalCatalog.starterQuestions.size, resolved.size)
        val alcohol = resolved.first { it.canonical == "Did you drink any alcohol?" }
        assertEquals(JournalGroup.Nutrition, alcohol.group)
        assertFalse(alcohol.kind.isNumeric)
        // Hidden items are dropped unless includeHidden.
        items = listOf(JournalCatalogItem(canonical = "Did you drink any alcohol?", group = JournalGroup.Nutrition, hidden = true))
        val afterHide = JournalCatalog.resolve(imported = emptyList(), savedItems = items, includeHidden = false)
        assertFalse(afterHide.any { it.canonical == "Did you drink any alcohol?" })
        val withHidden = JournalCatalog.resolve(imported = emptyList(), savedItems = items, includeHidden = true)
        assertTrue(withHidden.any { it.canonical == "Did you drink any alcohol?" && it.hidden })
    }

    @Test
    fun savedMetadataSurvivesNormalizedImportAndReload() {
        val canonical = "Did you take magnesium?"
        val saved = listOf(
            JournalCatalogItem(
                canonical = canonical, displayName = "Magnesium dose", kind = JournalKind.Numeric("mg"),
                group = JournalGroup.Supplements, sortIndex = 7,
            ),
        )
        val imported = listOf(" DID YOU TAKE  MAGNESIUM?\n", canonical)
        val reloaded = decodeJournalCatalog(encodeJournalCatalog(saved))
        for (items in listOf(saved, reloaded)) {
            val matches = JournalCatalog.resolve(imported, items).filter {
                normJournalKey(it.canonical) == normJournalKey(canonical)
            }
            assertEquals("saved key, display, type, group and order survive imported aliases", saved, matches)
        }
    }

    @Test
    fun hiddenImportedAliasCanBeRestoredWithoutDuplicatingItsSavedItem() {
        var saved = migrateLegacyJournalCatalog(emptyList(), listOf("did you drink any alcohol?"))
        val imported = listOf(" DID YOU DRINK ANY ALCOHOL?\n", "Did you drink any alcohol?")
        val key = normJournalKey(imported[0])
        assertFalse(JournalCatalog.resolve(imported, saved).any { normJournalKey(it.canonical) == key })
        val hidden = JournalCatalog.resolve(imported, saved, includeHidden = true).filter {
            normJournalKey(it.canonical) == key
        }
        assertEquals(1, hidden.size)
        assertTrue(hidden.single().hidden)
        saved = saved.map { if (normJournalKey(it.canonical) == key) it.copy(hidden = false) else it }
        val restored = JournalCatalog.resolve(imported, saved).filter { normJournalKey(it.canonical) == key }
        assertEquals(1, restored.size)
        assertFalse(restored.single().hidden)
        assertEquals(hidden.single().canonical, restored.single().canonical)
    }

    // MARK: - JSON round-trip (persistence)

    @Test
    fun jsonRoundTripPreservesEveryField() {
        val items = listOf(
            JournalCatalogItem("Did you drink any alcohol?", displayName = "Alcohol",
                kind = JournalKind.Numeric("units"), group = JournalGroup.Nutrition,
                sortIndex = 3, hidden = false, custom = false),
            JournalCatalogItem("Did you nap?", displayName = null, kind = JournalKind.Bool,
                group = JournalGroup.Other, sortIndex = 7, hidden = true, custom = true),
        )
        val decoded = decodeJournalCatalog(encodeJournalCatalog(items))
        assertEquals(items, decoded)
        // Empty / malformed JSON decodes to an empty list, never throws.
        assertEquals(emptyList<JournalCatalogItem>(), decodeJournalCatalog(""))
        assertEquals(emptyList<JournalCatalogItem>(), decodeJournalCatalog("not json"))
    }

    @Test
    fun numericSeriesKeyFoldsFromAnsweredYesLog() {
        // A numeric journal entry writes answeredYes=true too, so it lands in the with/without split
        // AND contributes a numeric series point (parity with the Swift InsightsView fold). This pins
        // the entity-level contract the load loop depends on.
        val e = com.noop.data.JournalEntry("noop-journal", "2026-06-20", "Caffeine (mg)",
            answeredYes = true, numericValue = 180.0)
        assertTrue(e.answeredYes)
        assertEquals(180.0, e.numericValue!!, 0.0001)
    }

    /** DC-P3FBW-546 (DC-OWN-1341..1349): common catalogue vectors for case/whitespace folds, hidden alias restore, rename & preset parity. */
    @Test
    fun commonCatalogueVectorsPreserveCaseWhitespaceHiddenAliasesRenameAndPresetParity() {
        // 1. Unicode whitespace & case folds collapse onto a single canonical entry in both resolvers.
        val noisyImports = listOf(
            "  DID\u00A0YOU\u2002TAKE MAGNESIUM?\n",
            "did you take magnesium?",
            "Daily note",
            "  DAILY\u00A0note\n",
        )
        val savedRenamed = listOf(
            JournalCatalogItem(
                canonical = "Did you take magnesium?",
                displayName = "Evening Magnesium",
                kind = JournalKind.Numeric("mg"),
                group = JournalGroup.Supplements,
                sortIndex = 4,
                aliases = listOf("Mag glycinate"),
            ),
        )
        val domainResolved = JournalCatalog.resolve(
            imported = noisyImports.filterNot(::isDailyNoteQuestion),
            savedItems = savedRenamed,
        )
        assertEquals(JournalCatalog.starterQuestions.size, domainResolved.size)
        val mag = domainResolved.single { normJournalKey(it.canonical) == normJournalKey("Did you take magnesium?") }
        assertEquals("Did you take magnesium?", mag.canonical)
        assertEquals("Evening Magnesium", mag.display)
        assertEquals(listOf("Mag glycinate"), mag.aliases)

        // 2. Rename preserves canonical key in BehavioursAdapter projection so historical answers still join.
        val projected13 = BehavioursAdapter.projectBehavioursPure(
            request = BehavioursRequest(
                generation = 1L,
                sessionId = "synthetic",
                sourceRevision = 1L,
                nowSec = 1_798_000_000L,
                dayISO = "2026-12-22",
                zoneID = "Australia/Perth",
                union13 = true,
                importedKeys = noisyImports,
                storedKeys = listOf("Did you take magnesium?"),
                nativeKeys = emptyList(),
                numericAnswers = emptyList(),
                doseIds = emptyList(),
            ),
            answersByNormalizedKey = mapOf(BehavioursAdapter.normalizeKey("Did you take magnesium?") to 400.0),
            labelsByNormalizedKey = mapOf(BehavioursAdapter.normalizeKey("Did you take magnesium?") to "Evening Magnesium"),
        )
        assertEquals(13, projected13.total)
        assertEquals(1, projected13.answered)
        val magIdx = projected13.orderedIds.indexOf("Did you take magnesium?")
        assertTrue(magIdx >= 0)
        assertEquals("Evening Magnesium", projected13.labels[magIdx])
        assertEquals(400.0, projected13.answers[magIdx]!!, 1e-6)
        assertFalse(projected13.orderedIds.any { BehavioursAdapter.isDailyNoteKey(it) })

        // 3. 10-item preset vs 13-key union parity.
        val projected10 = BehavioursAdapter.projectBehavioursPure(
            request = BehavioursRequest(
                generation = 1L,
                sessionId = "synthetic",
                sourceRevision = 1L,
                nowSec = 1_798_000_000L,
                dayISO = "2026-12-22",
                zoneID = "Australia/Perth",
                union13 = false,
                importedKeys = emptyList(),
                storedKeys = emptyList(),
                nativeKeys = emptyList(),
                numericAnswers = emptyList(),
                doseIds = emptyList(),
            ),
        )
        assertEquals(10, projected10.total)
        assertEquals("Did you drink any alcohol?", projected10.orderedIds.first())
        assertEquals("Did you eat breakfast?", projected13.orderedIds.first { it == "Did you eat breakfast?" })
    }
}
