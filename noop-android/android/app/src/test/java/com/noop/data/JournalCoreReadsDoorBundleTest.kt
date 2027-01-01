package com.noop.data

import android.app.Application
import com.noop.biohack.InMemoryBiohackStore
import com.noop.core.CoreBiohack
import java.io.File
import java.time.ZoneOffset
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class JournalCoreReadsDoorBundleTest {
    private val json = GoldenSnapshotContract.json

    @After
    fun clearSeam() {
        CoreBiohack.callSeam = null
    }

    private fun golden(id: String): GoldenSnapshot {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir.parentFile != null && !File(dir, "spec/golden-snapshots").isDirectory) dir = dir.parentFile
        return GoldenSnapshotContract.decode(File(dir, "spec/golden-snapshots/$id.json").readText())
    }

    @Test
    fun journalReadsMakeASingleDoorBundleCall() = runBlocking {
        val s = golden("01_twelve_simultaneous_multi_route")
        val ops = mutableListOf<String>()
        val bundle = CoreBiohack.DoorBundleResponse(
            dayIso = s.biologicalDay,
            dueGroups = s.today.dueGroups,
            activeLotAlerts = s.today.activeLotAlerts,
            inventoryLots = s.substances.inventoryLots,
            stackRecipes = s.substances.stackRecipes,
            programs = s.substances.programs,
            programRollups = s.programRollups,
            adherenceSummary = s.adherenceSummary,
            siteRecommendations = s.substances.siteRecommendations,
        )
        val payload = json.encodeToString(CoreBiohack.DoorBundleResponse.serializer(), bundle)
        CoreBiohack.callSeam = { op, _ ->
            ops.add(op)
            if (op == CoreBiohack.DOOR_BUNDLE) payload else null
        }

        val store = InMemoryBiohackStore(emitMutationSignal = false)
        val loaded = JournalCoreReads.load(
            store = store,
            dbPath = "/tmp/goose_biohack.sqlite",
            zone = ZoneOffset.UTC,
            nowEpochSec = s.today.nowEpochSec,
            todayIso = s.biologicalDay,
            snapshot = null,
        )
        assertEquals(listOf(CoreBiohack.DOOR_BUNDLE), ops)
        assertTrue(loaded.fromCore)
        assertEquals(s.today.dueGroups, loaded.dueGroups)
        assertEquals(s.substances.inventoryLots, loaded.lots)
        assertEquals(s.substances.programs, loaded.programs)
        assertEquals(s.programRollups, loaded.rollups)
        assertEquals(s.adherenceSummary, loaded.adherence)
        assertEquals(s.substances.stackRecipes, loaded.stackRecipes)
        assertEquals(s.today.activeLotAlerts, loaded.activeLotAlerts)
    }
}
