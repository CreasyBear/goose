package com.noop.biohack

import android.app.Application
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteReadOnlyDatabaseException
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE, application = Application::class)
class BiohackStoreWindowAndDowngradeTest {
    @Test
    fun indexedWindowRespectsMillisecondBoundsAndCompound() = withDatabase { context, name ->
        FakeCoreBiohackSeam.openStore(context, name).use { store ->
            store.logDose(dose("early", "caffeine", 100))
            store.logDose(dose("included", "CAFFEINE", 101))
            store.logDose(dose("other", "melatonin", 101))
            store.logDose(dose("late", "caffeine", 102))
            assertEquals(listOf("included"), store.listDosesInWindow(100_001, 101_999, "caffeine").map { it.id })
            assertEquals(listOf("included", "other"), store.listDosesInWindow(101_000, 101_000).map { it.id })
            assertTrue(store.listDosesInWindow(101_001, 101_999).isEmpty())
        }
    }

    @Test
    fun newerSchemaOpensReadOnlyAndKeepsVersionAndDoses() = withDatabase { context, name ->
        val original = dose("preserved", "caffeine", 100)
        FakeCoreBiohackSeam.openStore(context, name).use { it.logDose(original) }
        val store = FakeCoreBiohackSeam.openStore(context, name, mode = BiohackStoreMode.READ_ONLY)
        store.use {
            assertEquals(listOf(original.id), it.listAllDoses().map { d -> d.id })
            assertTrue(it.storeHandle.isReadOnly)
            assertThrows(IllegalStateException::class.java) {
                it.logDose(dose("refused", "caffeine", 101))
            }
        }
        assertEquals(listOf(original.id), FakeCoreBiohackSeam.openStore(context, name).use { it.listAllDoses().map { d -> d.id } })
    }

    private fun withDatabase(body: (Application, String) -> Unit) {
        val context = RuntimeEnvironment.getApplication()
        val name = "biohack-window-${UUID.randomUUID()}.sqlite"
        try {
            body(context, name)
        } finally {
            context.deleteDatabase(name)
        }
    }

    private fun dose(id: String, compound: String, ts: Long) =
        DoseEvent(id = id, compoundId = compound, compoundName = compound, doseMg = 10.0,
            takenAtEpochSec = ts, halfLifeHours = 4.0)

    @After
    fun tearDownFakeBiohackSeam() {
        FakeCoreBiohackSeam.uninstall()
    }
}
