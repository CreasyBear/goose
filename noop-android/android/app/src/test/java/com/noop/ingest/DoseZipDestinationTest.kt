package com.noop.ingest

import android.app.Application
import com.noop.biohack.DoseEvent
import com.noop.biohack.JournalQuantity
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import java.io.ByteArrayOutputStream
import java.io.File
import java.lang.reflect.Proxy
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class DoseZipDestinationTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun theFileIsTheLegacyArchiveAndOnlyTheRequestedExtraMember() = runBlocking {
        val context = RuntimeEnvironment.getApplication()
        val workout = WorkoutRow("my-whoop", 60, 120, "Walk", source = "manual")
        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, method, args ->
            when (method.name) {
                "workouts" -> if (args?.first() == "my-whoop") listOf(workout) else emptyList()
                "days", "sleepSessions", "editedSleepSessions", "pairedDevices", "journal", "metricSeries", "metricKeys" -> emptyList<Any>()
                else -> error(method.name)
            }
        } as WhoopDao
        val repo = WhoopRepository(dao)
        val existing = linkedMapOf(
            "physiological_cycles.csv" to WhoopCsvExporter.cyclesCsv(emptyList(), emptyMap()),
            "sleeps.csv" to WhoopCsvExporter.sleepsCsv(emptyList(), { "" }),
            "workouts.csv" to WhoopCsvExporter.workoutsCsv(listOf(workout)) { "manual" },
            "journal_entries.csv" to WhoopCsvExporter.journalCsv(emptyList()),
            "noop_metric_series.json" to "[]",
        )
        val plain = File(temp.root, "plain.zip")
        plain.writeBytes(WhoopCsvExporter.exportZip(repo, "my-whoop").zip)
        val legacy = ByteArrayOutputStream()
        ZipFile(plain).use { actual ->
            ZipOutputStream(legacy).use { expected ->
                for ((name, text) in existing) {
                    // The established writer stamps entries with wall time. Replay those timestamps.
                    expected.putNextEntry(ZipEntry(name).apply { time = actual.getEntry(name).time })
                    expected.write(text.toByteArray())
                    expected.closeEntry()
                }
            }
        }
        assertArrayEquals(legacy.toByteArray(), plain.readBytes())

        val store = FakeCoreBiohackSeam.openStore(context, "dose-export.sqlite")
        val snapshot = try {
            store.logDose(DoseEvent("D", "tea", "Tea", 30.0, 60, 5.0, utcOffsetSeconds = 0))
            store.logDose(DoseEvent("E", "journal_blend", "My blend", 0.0, 120, 0.0,
                doseUnknown = true, journalQuantity = JournalQuantity("2.50", "scoops"), utcOffsetSeconds = -18000))
            DoseCsvSnapshot.from(store.doseExportPayloads(), ZoneOffset.UTC)
        } finally { store.close() }
        val withDoses = File(temp.root, "with-doses.zip")
        withDoses.writeBytes(WhoopCsvExporter.exportZip(repo, "my-whoop", snapshot.confirmedCsv(snapshot.digest)).zip)
        ZipFile(withDoses).use { zip ->
            assertEquals(existing.keys.toList() + "doses.csv", zip.entries().asSequence().map { it.name }.toList())
            for ((name, text) in existing) assertArrayEquals(text.toByteArray(), zip.getInputStream(zip.getEntry(name)).readBytes())
            assertEquals(listOf(
                "1970-01-01T00:01:00Z,Tea,30,mg,Oral,Logged,D,",
                "1969-12-31T19:02:00-05:00,My blend,2.50,scoops,,Logged,E,",
            ), zip.getInputStream(zip.getEntry("doses.csv")).bufferedReader().readLines().drop(1))
        }
    }

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
