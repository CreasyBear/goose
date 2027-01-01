package com.noop.ui.goose


import com.noop.ui.biohack.IntakeCommitExecutor
import com.noop.ui.biohack.IntakeFoodBackend
import com.noop.ui.biohack.IntakeStagingPersistence
import com.noop.ui.biohack.IntakeStagingReducer
import com.noop.ui.biohack.IntakeStagingState
import com.noop.ui.biohack.StagedIntakeItem
import com.noop.ui.trends.ioDispatcher
import com.noop.biohack.InMemoryBiohackStore
import com.noop.core.CoreFood
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Way-out behaviour proof, risk "double logging after the app dies mid-save".
 *
 * The capture tray is saved with `rememberSaveable` (GooseIntakeCaptureSheet.kt:574-577) and the sheet's open
 * state is saveable too (GooseActionFlows.kt:213, GooseRoot.kt:297), so after process death the tray comes back.
 * `encode` keeps a COMMITTING tray (GooseIntakeCaptureSheet.kt:303) and `decode` returns it as STAGING (:383), so
 * the user taps Log again. Doses survive this: their occurrence ids are saved (:333, :479) and `logDose` replays
 * the same id as a no-op. Food has no id until `logCart`/`logQuick` returns one (GooseIntakeStagingState.kt:823-838),
 * so the replay writes the meal a second time.
 *
 * The first `commit` below stands for the run that wrote the food and died before the receipt reached the UI.
 * Expected to FAIL on rc-h16 (two food entries). Not run: written without a build.
 */
class WayOutCaptureReplayProofTest {

    private class CountingFood : IntakeFoodBackend {
        val entries = LinkedHashMap<String, CoreFood.Entry>()

        override fun logCart(lines: List<CoreFood.CartLine>, atEpochSec: Long, mealSlot: String?, origin: String) =
            emptyList<CoreFood.Entry>()

        override fun logQuick(
            name: String, kcal: Double, proteinG: Double?, carbsG: Double?, fatG: Double?,
            atEpochSec: Long, mealSlot: String?, origin: String,
        ): List<CoreFood.Entry> {
            val id = "food_quick_${entries.size + 1}"
            val entry = CoreFood.Entry(
                id = id, loggedAt = atEpochSec, day = DAY.toString(), meal = mealSlot, foodId = null, name = name,
                brand = null, grams = 100.0, portionLabel = null, totals = mapOf("energy_kcal" to kcal), per100g = null,
                origin = origin, healthId = null,
            )
            entries[id] = entry
            return listOf(entry)
        }

        override fun deleteEntries(ids: List<String>) =
            com.noop.core.CoreFood.Removed(ids.mapNotNull { entries.remove(it) }, null, withDoses = false)
        override fun takeBack(ids: List<String>, doses: List<String>) = com.noop.core.CoreFood.TakenBack.Done(deleteEntries(ids).entries)

        override fun entriesForDay(dayKey: String) = entries.values.filter { it.day == dayKey }
    }

    @Test fun retryingARestoredCommittingTrayDoesNotLogTheMealTwice() = runBlocking {
        val store = InMemoryBiohackStore()
        val food = CountingFood()
        val at = DAY.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
        val tray = listOf(StagedIntakeItem.Food(key = "food:quick_oats", label = "Oats", origin = "quick", quickKcal = 350.0))

        // What the saver wrote when the user tapped Log, before the commit coroutine ran.
        val saved = IntakeStagingPersistence.encode(IntakeStagingState.Committing(tray, at))

        IntakeCommitExecutor.commit(tray, at, DAY.toString(), null, store, food, ZoneOffset.UTC,
            nowEpochMs = 1_000L, ioDispatcher = Dispatchers.Unconfined)
        // Process dies here: the receipt never reaches the sheet. On relaunch the tray is restored and retried.
        val restored = IntakeStagingPersistence.decode(saved) as IntakeStagingState.Staging
        assertEquals("the meal stays in the restored tray", tray, restored.items)
        IntakeCommitExecutor.commit(restored.stagedItems, at, DAY.toString(), null, store, food, ZoneOffset.UTC,
            nowEpochMs = 60_000L, ioDispatcher = Dispatchers.Unconfined, replay = restored.replay)

        assertEquals("one tapped meal must be one food entry", 1, food.entriesForDay(DAY.toString()).size)
    }

    @Test fun aRestoredTrayWhoseMealWasNeverWrittenLogsItOnce() = runBlocking {
        val store = InMemoryBiohackStore()
        val food = CountingFood()
        val at = DAY.atTime(12, 0).toEpochSecond(ZoneOffset.UTC)
        val tray = listOf(StagedIntakeItem.Food(key = "food:quick_oats", label = "Oats", origin = "quick", quickKcal = 350.0))
        val restored = IntakeStagingPersistence.decode(
            IntakeStagingPersistence.encode(IntakeStagingState.Committing(tray, at))) as IntakeStagingState.Staging

        IntakeCommitExecutor.commit(restored.stagedItems, at, DAY.toString(), null, store, food, ZoneOffset.UTC,
            nowEpochMs = 60_000L, ioDispatcher = Dispatchers.Unconfined, replay = restored.replay)

        assertEquals("a staged meal must not be lost", 1, food.entriesForDay(DAY.toString()).size)
    }

    @Test fun aFailedReplayStaysAReplay() {
        val tray = listOf(StagedIntakeItem.Food(key = "food:quick_oats", label = "Oats", origin = "quick", quickKcal = 350.0))
        val restored = IntakeStagingState.Staging(tray, 1L, replay = true)
        val failed = IntakeStagingReducer.markCommitFailed(IntakeStagingReducer.beginCommit(restored))
        assertEquals(restored, failed)
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 12, 1)
    }
}
