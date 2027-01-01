package com.noop.biohack

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import java.io.File
import java.time.Instant
import java.time.ZoneOffset
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The update of a phone in use, from the journal that 0.2.0 to 0.2.2 wrote (version 5), through the packaged core and the op that
 * the app starts with. It breaks when a record is lost or changed.
 */
@RunWith(AndroidJUnit4::class)
class V022UpgradeIT {
    private val folder = File(ApplicationProvider.getApplicationContext<Context>().cacheDir, "v022-upgrade-${UUID.randomUUID()}")
    private val journal = File(folder, "goose_biohack.sqlite")
    private val nowSec = 1_798_074_000L

    @After
    fun removeTheJournal() {
        folder.deleteRecursively()
    }

    // The phone is not where the programs were made.
    private suspend fun open() = CoreBiohack.ensureSchema(
        dbPath = journal.absolutePath,
        zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec)),
        nowEpochSec = nowSec,
    )

    @Test
    fun theUpdateKeepsEveryRecordOfTheOldApp() = runBlocking {
        V5Journal.write(journal)
        val before = V5Journal.records(journal)
        assertTrue("the sample has a record in every table", before.values.none { it.isEmpty() })

        val opened = open()
        assertEquals(5, opened.foundVersion)
        assertEquals(BiohackStoreProvider.DB_VERSION, opened.currentVersion)
        assertEquals("the one dose that cannot be read is kept and counted", 1, opened.unindexedDoses)

        val after = V5Journal.records(journal)
        V5Journal.assertKept(before, after, except = setOf("pk_dose_schedules.payload"))
        assertNull("no site is made up for an old injection", after.getValue("dose_logs").getValue("text dose-injected")["injection_site"])
        assertEquals(
            "nobody made a record but the store: the place of each compound, which is its colour",
            mapOf("goose_twin_state" to setOf("text compound_places")), V5Journal.added(before, after),
        )
        // A program says the same as before, and also the day and the minute of its first dose, where it was made.
        for ((id, day, minute) in listOf(
            Triple("sched_semaglutide_1", "2026-11-14", 1_260), Triple("sched_melatonin_1", "2026-11-20", 1_350),
        )) {
            fun plan(records: Records) = JSONObject(records.getValue("pk_dose_schedules").getValue("text $id")["payload"]!!.removePrefix("text "))
            val expected = plan(before).put("startDayIso", day)
            val steps = expected.getJSONArray("steps")
            for (i in 0 until steps.length()) steps.getJSONObject(i).put("targetLocalMin", minute)
            assertEquals(id, plain(expected), plain(plan(after)))
        }

        val zone = CoreGooseWire.ZoneRecord.of(ZoneOffset.UTC, Instant.ofEpochSecond(nowSec))
        val copies = CoreBiohack.keptJournals(journal.absolutePath, zone, nowSec * 1_000L).rows.map { it.copy }
        assertEquals("the journal as it was lies beside it", listOf(5), copies.map { it.version })
        assertEquals("and it is whole", before, V5Journal.records(File(copies.single().path)))

        assertEquals(BiohackStoreProvider.DB_VERSION, open().foundVersion)
        assertEquals("a second open changes nothing", after, V5Journal.records(journal))
    }

    private fun plain(value: Any?): Any? = when (value) {
        is JSONObject -> value.keys().asSequence().associateWith { plain(value.get(it)) }
        is JSONArray -> (0 until value.length()).map { plain(value.get(it)) }
        is Number -> value.toDouble()
        else -> value
    }
}
