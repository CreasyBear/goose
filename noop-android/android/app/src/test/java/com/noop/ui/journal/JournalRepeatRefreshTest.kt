package com.noop.ui.journal

import android.content.Context
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToKeyAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToKey
import com.noop.TestBleApplication
import com.noop.biohack.BiohackStoreProvider
import com.noop.biohack.DoseEvent
import com.noop.biohack.FakeCoreBiohackSeam
import com.noop.biohack.JournalQuantity
import com.noop.biohack.pk.ClinicalCatalog
import com.noop.biohack.pk.Route
import com.noop.core.CoreBiohack
import com.noop.core.CoreGoose
import com.noop.core.CoreGooseWire
import com.noop.data.JournalStore
import com.noop.domain.GooseSessionClock
import com.noop.domain.GooseSessionClocks
import com.noop.domain.LogicalDay
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.today.TodayCoreBase
import com.noop.ui.today.TodayLevels
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(
    sdk = [34], qualifiers = "w400dp-h900dp-xhdpi", application = JournalRepeatRefreshTest.App::class,
    shadows = [JournalRepeatRefreshTest.Clock::class, JournalRepeatRefreshTest.DayRead::class],
)
class JournalRepeatRefreshTest {
    class App : TestBleApplication() {
        override fun onCreate() = Unit
    }

    // The tap, read and Undo are in the same minute, on both the UI and IO threads.
    @Implements(GooseSessionClocks::class, isInAndroidSdk = false)
    class Clock {
        @Implementation fun current(): GooseSessionClock = GooseSessionClocks.fixed(minute.plusSeconds(second), zone)
    }

    // Supply the empty level plots normally computed by Swift. Read the rows from the same
    // journal that handles Repeat, including the original dose lookup under writer admission.
    @Implements(JournalDay.Companion::class, isInAndroidSdk = false)
    internal class DayRead {
        @Implementation
        suspend fun read(context: Context, date: LocalDate, zone: ZoneId): JournalDay {
            val at = GooseSessionClocks.current().nowSec()
            val window = LogicalDay.window(date, zone)
            val doses = JournalStore.biohackStoreOrShut(context).dosesForWindow(window.first, window.last)
            if (doses.size == 3) releaseRead.await()
            val core = CoreGooseWire.CoreTodaySnapshot(
                date.toString(), window.first, window.last + 1, at, date.atTime(23, 0).atZone(zone).toEpochSecond(),
                emptyList(), emptyList(), null, 0.0, 0.0, 0, false, 0, emptyList(), 0, 0, 0, emptyList(),
            )
            val base = TodayCoreBase(core, emptyList(), emptyList())
            return JournalDay(
                date, zone, true, at, base,
                CoreGooseWire.CoreSubstancesSnapshot(
                    window.first, window.last + 1, at, emptyList(), emptyList(), 0.0, emptyList(), emptyList(), emptyList(),
                ),
                listOf(ClinicalCatalog.MAGNESIUM_GLYCINATE), emptyList(), emptyList(), 0, null,
                doses, CoreBiohack.LevelChoice(emptyList(), emptyList()), TodayLevels(base),
            )
        }
    }

    private companion object {
        val zone: ZoneId = ZoneId.systemDefault()
        val day: LocalDate = LocalDate.of(2026, 12, 29)
        val minute = day.atTime(12, 16).atZone(zone).toInstant()
        @Volatile var second = 0L
        lateinit var releaseRead: CompletableDeferred<Unit>
    }

    private val compose = createComposeRule()
    private val commits = AtomicInteger()
    private val undos = AtomicInteger()
    private val fixture = object : ExternalResource() {
        private val previous = CoreGoose.callSeam

        override fun before() {
            second = 0L
            releaseRead = CompletableDeferred()
            BiohackStoreProvider.startOver()
            FakeCoreBiohackSeam.install()
            CoreBiohack.callSeam = this@JournalRepeatRefreshTest::journal
            CoreGoose.callSeam = { op, args ->
                if (op == CoreGoose.DOSE_COMMIT_PREVIEW) {
                    """{"draftHash":"synthetic","sentence":"Log dose","spoken":"Log dose","blockers":[]}"""
                } else previous?.invoke(op, args)
            }
        }

        override fun after() {
            releaseRead.complete(Unit)
            CoreGoose.callSeam = previous
            BiohackStoreProvider.startOver()
            FakeCoreBiohackSeam.uninstall()
        }
    }

    @get:Rule val rules: RuleChain = RuleChain.outerRule(fixture).around(compose)

    // The fake core stores commit receipts under the stack API. Expose those same receipts
    // to the journal's general Undo API, including their actual deadline and removal.
    private fun journal(op: String, args: String): String {
        if (op == CoreBiohack.COMMIT_DOSE) commits.incrementAndGet()
        if (op != "biohack.undoList" && op != "biohack.undo") return FakeCoreBiohackSeam.dispatch(op, args)
        val request = JSONObject(args)
        request.put("nowMs", request.getLong("nowEpochMs"))
        fun call(name: String) = JSONObject(FakeCoreBiohackSeam.dispatch(name, request.toString()))
        if (op == "biohack.undo") {
            request.put("stackCaptureId", request.getString("operationId"))
            check(call("biohack.undoStackBatch").getString("status") == "UNDONE")
            undos.incrementAndGet()
            return call("biohack.journalRevision").put("answer", "done")
                .put("kind", JSONObject.NULL).put("name", JSONObject.NULL).put("atMs", JSONObject.NULL).toString()
        }
        val receipts = call("biohack.openReceipts").getJSONArray("receipts")
        val operations = JSONArray()
        for (i in 0 until receipts.length()) {
            val receipt = receipts.getJSONObject(i)
            operations.put(JSONObject().put("id", receipt.getString("stackCaptureId")).put("kind", "dose.logged")
                .put("name", receipt.getString("sentence")).put("counts", JSONObject().put("doses", 1))
                .put("madeAtMs", receipt.getLong("commitUtcMs")).put("endsAtMs", receipt.getLong("undoDeadlineUtcMs")))
        }
        return call("biohack.journalRevision").put("operations", operations).toString()
    }

    @Test
    fun repeatAndUndoRefreshTakenAndReceiptBeforeTheNextMinute() {
        val store = FakeCoreBiohackSeam.backingStore(RuntimeEnvironment.getApplication())
        val magnesium = ClinicalCatalog.MAGNESIUM_GLYCINATE
        val number = DoseEvent("number", magnesium.id, magnesium.name, 120.0, minute.epochSecond - 120, 6.0, route = Route.SUBLINGUAL)
        store.logDose(number)
        store.logDose(DoseEvent("words", magnesium.id, magnesium.name, 0.0, minute.epochSecond - 60, 6.0,
            doseUnknown = true, journalQuantity = JournalQuantity("2", "scoops"), route = Route.ORAL))
        val originals = store.listAllDoses()
        val actions = JournalDosesActions(
            select = {}, openDose = { _, _ -> }, openCompound = {}, logDose = {}, openBodyResponse = {},
            openSchedule = {}, openPrograms = {}, openVials = {}, openCalendar = {}, openRecipes = {},
            openWeek = null, openBloodMarkers = null,
        )
        compose.setContent { GooseTheme { JournalDosesPage(day, actions) } }
        val list = compose.onNode(hasScrollToKeyAction())
        list.performScrollToKey("logged")
        fun taken(count: Int) = hasText("Taken") and hasText(count.toString())
        fun present(matcher: SemanticsMatcher) = compose.onAllNodes(matcher).fetchSemanticsNodes().isNotEmpty()
        val receipt = hasText("Logged 120", substring = true) and hasText(magnesium.name, substring = true)
        val repeat = compose.onNodeWithTag("doses.repeat")
        compose.waitUntil(5_000) { present(taken(2)) }
        // Keep the section at the top once the preceding plot and cards have loaded.
        list.performScrollToKey("logged")
        compose.onNode(taken(2)).assertIsDisplayed()
        compose.onNode(receipt).assertDoesNotExist()
        second = 43
        repeat.assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitUntil(5_000) { present(receipt) }
        compose.onNode(taken(2)).assertIsDisplayed()
        repeat.assertIsNotEnabled()
        releaseRead.complete(Unit)
        compose.waitUntil(5_000) { present(taken(3)) && present(hasTestTag("doses.repeat") and isEnabled()) }
        compose.onNode(taken(3)).assertIsDisplayed()
        val added = store.listAllDoses().single { it !in originals }
        assertEquals(minute.epochSecond + 43, added.takenAtEpochSec)
        assertEquals(number.doseAmount, added.doseAmount, 0.0)
        assertEquals(Route.SUBLINGUAL, added.recordedRoute)
        val row = hasTestTag("doses.taken.${added.id}")
        compose.onNode(row).assertIsDisplayed()
        compose.onNode(receipt).assertIsDisplayed()
        repeat.assertIsEnabled()
        compose.onNode(hasContentDescription("Undo Logged 120", substring = true)).assertIsDisplayed().performClick()
        compose.waitUntil(5_000) { present(taken(2)) && !present(receipt) }
        compose.onNode(taken(2)).assertIsDisplayed()
        compose.onNode(row).assertDoesNotExist()
        originals.forEach { compose.onNodeWithTag("doses.taken.${it.id}").assertIsDisplayed() }
        assertEquals(originals, store.listAllDoses())
        assertEquals(1, commits.get())
        assertEquals(1, undos.get())
    }
}
