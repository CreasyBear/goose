package com.noop.ui

import com.noop.data.JournalEntry
import com.noop.data.WhoopRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class JournalIsolationTest {

    @Test
    fun writingAndSkippingUnderJournalDeviceIdNeverMutatesOrDeletesImportedWhoopRows() = runBlocking {
        val table = LinkedHashMap<Triple<String, String, String>, JournalEntry>()
        val importedQuestion = "Did you drink any alcohol?"
        val nativeOnlyQuestion = "Did you take magnesium?"
        val day = "2026-06-15"

        // Seed an imported WHOOP CSV journal row under "my-whoop"
        val importedRow = JournalEntry(
            deviceId = WhoopRepository.WHOOP_SOURCE,
            day = day,
            question = importedQuestion,
            answeredYes = true,
        )
        table[Triple(importedRow.deviceId, importedRow.day, importedRow.question)] = importedRow

        val readByDevice: suspend (String, String, String) -> List<JournalEntry> = { dev, from, to ->
            table.values.filter { it.deviceId == dev && it.day in from..to }
        }
        val upsert: suspend (List<JournalEntry>) -> Unit = { rows ->
            for (r in rows) {
                table[Triple(r.deviceId, r.day, r.question)] = r
            }
        }
        val delete: suspend (String, String, String) -> Unit = { dev, d, q ->
            table.remove(Triple(dev, d, q))
        }

        // 1. User overrides imported answer to NO via native journal (active strap is "whoop-mg-01")
        JournalIsolation.writeNativeAnswer(day, importedQuestion, answeredYes = false, upsert = upsert)
        JournalIsolation.writeNativeAnswer(day, nativeOnlyQuestion, answeredYes = true, upsert = upsert)

        // Verify ALL writes landed strictly under JOURNAL_DEVICE_ID ("noop-journal")
        assertTrue(table.containsKey(Triple(JOURNAL_DEVICE_ID, day, importedQuestion)))
        assertTrue(table.containsKey(Triple(JOURNAL_DEVICE_ID, day, nativeOnlyQuestion)))
        // Verify original "my-whoop" imported row is 100% untouched!
        assertEquals(true, table[Triple(WhoopRepository.WHOOP_SOURCE, day, importedQuestion)]?.answeredYes)

        // Verify merged read surfaces native override winning on collision + native-only entry
        val mergedAfterWrite = JournalIsolation.readMerged("whoop-mg-01", day, day, readByDevice)
        assertEquals(2, mergedAfterWrite.size)
        val mergedAlcohol = mergedAfterWrite.first { it.question == importedQuestion }
        assertEquals(JOURNAL_DEVICE_ID, mergedAlcohol.deviceId)
        assertEquals(false, mergedAlcohol.answeredYes)

        // 2. User hits SKIP on BOTH questions -> clears ONLY "noop-journal" overrides
        JournalIsolation.clearNativeOverride(day, importedQuestion, delete = delete)
        JournalIsolation.clearNativeOverride(day, nativeOnlyQuestion, delete = delete)

        // Native overrides are gone, while "my-whoop" imported CSV row survives intact!
        assertTrue(table.values.none { it.deviceId == JOURNAL_DEVICE_ID })
        val untouchedImported = table[Triple(WhoopRepository.WHOOP_SOURCE, day, importedQuestion)]
        assertEquals(importedRow, untouchedImported)

        // Merged read now faithfully reflects the preserved imported WHOOP CSV row
        val mergedAfterSkip = JournalIsolation.readMerged("whoop-mg-01", day, day, readByDevice)
        assertEquals(1, mergedAfterSkip.size)
        assertEquals(WhoopRepository.WHOOP_SOURCE, mergedAfterSkip.first().deviceId)
        assertEquals(true, mergedAfterSkip.first().answeredYes)
    }
}
