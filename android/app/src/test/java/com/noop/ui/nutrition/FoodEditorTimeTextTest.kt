package com.noop.ui.nutrition

import android.app.Application
import android.provider.Settings
import android.text.format.DateFormat
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import com.noop.core.CoreStoreError
import com.noop.core.Result
import com.noop.corebridge.FoodAdapter
import com.noop.readmodel.MealAction
import com.noop.readmodel.MealActionRequest
import com.noop.readmodel.MealEditIntent
import com.noop.readmodel.MealEditRequest
import com.noop.readmodel.MealEditState
import com.noop.readmodel.PageAction
import com.noop.readmodel.VersionedMealChange
import com.noop.ui.MealEditPage
import com.noop.ui.capture.CaptureTimeState
import com.noop.ui.capture.EditedWallTimeState
import com.noop.ui.capture.parseCaptureTimeState
import com.noop.ui.designsystem.GooseDateFormats
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.designsystem.components.GooseAction
import com.noop.ui.designsystem.components.GooseDetailPage
import com.noop.ui.designsystem.components.GooseHeader
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The logged-food editor's time field shows Food's clock, which is 24-hour. The text it shows must parse back to the
 * same time, morning and afternoon, and a time typed in 12-hour form is refused rather than read as another hour.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], application = Application::class)
class FoodEditorTimeTextTest {
    @get:org.junit.Rule val files = org.junit.rules.TemporaryFolder()
    private val journalPath get() = java.io.File(files.root, "food.sqlite").absolutePath
    @get:Rule val compose = createComposeRule()
    private val zone = ZoneOffset.UTC
    private val day = LocalDate.parse("2026-12-02")
    /** Food's formatter, as `BindNutritionClock` now gives it. */
    private val dates = GooseDateFormats(locale = Locale.US)

    @After
    fun resetFoodAdapter() {
        FoodAdapter.resetForTest()
    }

    private fun epoch(hour: Int, minute: Int): Long = day.atTime(hour, minute).toEpochSecond(zone)

    @Test fun theTextTheFieldShowsParsesBackToItsOwnTime() {
        assertEquals("07:05", dates.time(epoch(7, 5), zone))
        assertEquals("14:05", dates.time(epoch(14, 5), zone))
        for ((hour, minute) in listOf(7 to 5, 14 to 5)) {
            val shown = dates.time(epoch(hour, minute), zone)
            assertEquals(shown, epoch(hour, minute), parseCaptureTimeState(shown, day, zone).resolvedEpochSec)
        }
    }

    @Test fun aTimeTypedInTwelveHourFormIsRefusedNotMisread() {
        for (typed in listOf("2:05 PM", "2:05\u00A0PM", "7:05 AM", "2:05pm")) {
            assertTrue(typed, parseCaptureTimeState(typed, day, zone) is CaptureTimeState.Unselected)
        }
        // A bare `7:05` is the 24-hour 07:05, never 19:05.
        assertEquals(epoch(7, 5), parseCaptureTimeState("7:05", day, zone).resolvedEpochSec)
    }

    @Test fun theEditorStepsAndTypesIn24HourText() {
        val shown = EditedWallTimeState(zone, epoch(14, 5), "14:05", "14:05")
        val stepped = shown.withSteppedEpoch(epoch(14, 20), zone) { sec, z -> dates.time(sec, z) }
        assertEquals("14:20", stepped.hmText)
        assertEquals(epoch(14, 20), stepped.resolveIn(day, zone).resolvedEpochSec)
        val typed = stepped.withTypedText("15:30", day, zone)
        assertEquals(epoch(15, 30), typed.currentEpochSec)
        // Typed in 12-hour form: the field refuses it (Save stays off) and keeps the last good time.
        val twelve = stepped.withTypedText("3:30 PM", day, zone)
        assertTrue(twelve.resolveIn(day, zone) is CaptureTimeState.Unselected)
        assertEquals(epoch(14, 20), twelve.currentEpochSec)
    }

    @Test fun projectedMealEditPageOn12HourDeviceKeepsInvalidAndAmbiguousTimesEditableWithOriginalItemId() {
        val app = RuntimeEnvironment.getApplication()
        Settings.System.putString(app.contentResolver, Settings.System.TIME_12_24, "12")
        assertFalse(DateFormat.is24HourFormat(app))

        // DST fall-back repeated wall clock (Europe/London 2026-10-25 01:30) stays unsavable until resolved.
        val london = ZoneId.of("Europe/London")
        val fallBackDay = LocalDate.of(2026, 10, 25)
        val repeatedState = parseCaptureTimeState("01:30", fallBackDay, london, logical = false)
        assertTrue("Expected Repeated DST state, got $repeatedState", repeatedState is CaptureTimeState.Repeated)
        assertFalse(repeatedState.canSave)

        val originalId = "entry-oat-7"
        val emitted = mutableListOf<MealEditIntent>()
        val baseState = MealEditState(
            generation = 1L,
            sourceRevision = 1L,
            dayISO = fallBackDay.toString(),
            zoneID = london.id,
            source = "core",
            missingReasons = emptyList(),
            mealId = originalId,
            revision = 4L,
            title = "Rolled Oats",
            kcal = 310.0,
            fieldErrors = emptyList(),
        )

        compose.setContent {
            GooseTheme {
                // The production detail page scrolls the editor as one lazy-list item.
                GooseDetailPage(
                    header = GooseHeader(title = "Edit meal", back = GooseAction(label = "Back", run = {})),
                    figure = { MealEditPage(state = baseState, send = { emitted += it }) },
                )
            }
        }
        compose.waitForIdle()

        // Typing 12-hour "3:30 PM" on a 12-hour device is refused (Save stays disabled) while keeping field editable.
        compose.onNodeWithContentDescription("Logged time (HH:MM)").performTextReplacement("3:30 PM")
        compose.waitForIdle()
        compose.onNodeWithTag("meal_edit_save_cta").assertIsNotEnabled()
        compose.onNodeWithText("This clock time is ambiguous or skipped on 2026-10-25. Adjust the time to save.").assertExists()
        assertTrue(emitted.isEmpty())

        // Valid 24-hour "14:20" enables Save and preserves exact original item ID.
        compose.onNodeWithContentDescription("Logged time (HH:MM)").performTextReplacement("14:20")
        compose.waitForIdle()
        assertEquals(listOf(PageAction.edit), emitted.map { it.action })
        assertEquals("time:14:20", emitted.single().draftId)
        compose.onNodeWithTag("meal_edit_save_cta").performScrollTo().assertIsDisplayed().assertIsEnabled().performClick()
        compose.waitForIdle()
        assertEquals(listOf(PageAction.edit, PageAction.save), emitted.map { it.action })

        val saved = emitted.lastOrNull()
        assertNotNull(saved)
        assertEquals(PageAction.save, saved!!.action)
        assertEquals(originalId, saved.entityId)
        assertTrue(saved.draftId?.contains("mealId=$originalId") == true)
        assertTrue(saved.draftId?.contains("time=14:20") == true)
    }

    @Test
    fun editMealStagesEncodedPayloadResolvesEntryKeyRefusesAmbiguousGroupAndExecutesRecoverableUndo() = runBlocking {
        val dayIso = "2026-12-02"
        var lastEditArgs: JSONObject? = null
        var lastRevertArgs: JSONObject? = null
        var lastBiohackUndoArgs: JSONObject? = null

        val dayPayload = JSONObject()
            .put("day", dayIso)
            .put(
                "meals",
                JSONArray()
                    .put(
                        JSONObject()
                            .put("kind", "breakfast")
                            .put("start", epoch(8, 0))
                            .put(
                                "entries",
                                JSONArray()
                                    .put(JSONObject().put("id", "b1").put("loggedAt", epoch(8, 0)).put("day", dayIso).put("name", "Skyr").put("grams", 200.0).put("totals", JSONObject().put("energy_kcal", 160.0)))
                                    .put(JSONObject().put("id", "b2").put("loggedAt", epoch(8, 1)).put("day", dayIso).put("name", "Walnut").put("grams", 30.0).put("totals", JSONObject().put("energy_kcal", 200.0))),
                            ),
                    )
                    .put(
                        JSONObject()
                            .put("kind", "lunch")
                            .put("start", epoch(13, 0))
                            .put(
                                "entries",
                                JSONArray()
                                    .put(JSONObject().put("id", "l1").put("loggedAt", epoch(13, 0)).put("day", dayIso).put("name", "Pasta").put("grams", 300.0).put("per100g", JSONObject().put("energy_kcal", 270.0)).put("totals", JSONObject().put("energy_kcal", 810.0))),
                            ),
                    ),
            )
            .toString()

        FoodAdapter.runtimeAvailable = { true }
        FoodAdapter.hostJournalPathProvider = { journalPath }
        FoodAdapter.runtimeCall = { op, argsRaw ->
            when (op) {
                "food.day" -> dayPayload
                "food.edit" -> {
                    lastEditArgs = JSONObject(argsRaw)
                    JSONObject()
                        .put("changed", true)
                        .put("dosesSettled", true)
                        .put("updatedVersion", "v_after")
                        .put("previousVersion", "v_before")
                        .toString()
                }
                "food.revertEdit" -> {
                    lastRevertArgs = JSONObject(argsRaw)
                    """{"changed":true,"dosesSettled":true}"""
                }
                "food.delete" -> JSONObject()
                    .put("dosesSettled", true)
                    .put("removed", JSONArray().put(JSONObject().put("id", "l1").put("loggedAt", epoch(13, 0)).put("day", dayIso).put("name", "Pasta")))
                    .put("removal", JSONObject().put("id", "meal-removal:l1"))
                    .toString()
                "biohack.undo" -> {
                    lastBiohackUndoArgs = JSONObject(argsRaw)
                    """{"answer":"done"}"""
                }
                else -> null
            }
        }

        // 1. Multi-entry scoped group ID ("meal:2026-12-02:b1+b2") is refused on both preview and write
        val ambiguousPreview = (FoodAdapter.mealEdit(
            MealEditRequest(1L, "live", 1L, epoch(15, 0), dayIso, "UTC", "meal:2026-12-02:b1+b2", 0L, 180.0, null, null, null, null, null, null),
        ) as Result.Ok).value
        assertTrue("ambiguous_entry_selection" in ambiguousPreview.fieldErrors)

        val ambiguousWrite = FoodAdapter.editMeal(
            VersionedMealChange(
                sessionId = "live",
                generation = 1L,
                dayISO = dayIso,
                zoneID = "UTC",
                operationId = "op_ambig",
                expectedRevision = FoodAdapter.currentRevision(),
                mealId = "meal:2026-12-02:b1+b2",
                draftId = "mealId=meal:2026-12-02:b1+b2;grams=180",
            ),
        )
        assertEquals(Result.Err(CoreStoreError.Invalid), ambiguousWrite)
        assertEquals(null, lastEditArgs)

        // 2. Single-entry scoped meal ID ("meal:2026-12-02:l1") resolves actual entry "l1" and stages encoded MealEditPage payload
        val editRes = FoodAdapter.editMeal(
            VersionedMealChange(
                sessionId = "live",
                generation = 1L,
                dayISO = dayIso,
                zoneID = "UTC",
                operationId = "op_edit_l1",
                expectedRevision = FoodAdapter.currentRevision(),
                mealId = "meal:2026-12-02:l1",
                draftId = "mealId=meal:2026-12-02:l1;grams=180;time=13:45;slot=Lunch",
            ),
        )
        assertTrue(editRes is Result.Ok)
        val editReceipt = (editRes as Result.Ok).value
        val sentEdit = requireNotNull(lastEditArgs)
        assertEquals("l1", sentEdit.getString("id"))
        assertEquals(180.0, sentEdit.getDouble("grams"), 1e-6)
        assertEquals(epoch(13, 45), sentEdit.getLong("at"))
        assertEquals("lunch", sentEdit.getString("meal"))
        assertEquals(journalPath, sentEdit.getString("dbPath"))
        assertEquals(0, sentEdit.getJSONObject("zone").getInt("offsetSec"))

        // 3. Returned revertEdit undoToken executes food.revertEdit cleanly with journal & zone context
        val revertToken = requireNotNull(editReceipt.undoToken)
        assertTrue(revertToken.startsWith("revertEdit:"))
        val undoEditRes = FoodAdapter.undoFoodOperation(
            sessionId = "live",
            generation = 1L,
            dayISO = dayIso,
            zoneID = "UTC",
            operationId = "op_undo_edit_l1",
            expectedRevision = editReceipt.revision,
            undoToken = revertToken,
        )
        assertTrue(undoEditRes is Result.Ok)
        val sentRevert = requireNotNull(lastRevertArgs)
        assertEquals("v_after", sentRevert.getString("expected"))
        assertEquals("v_before", sentRevert.getString("previous"))
        assertEquals(journalPath, sentRevert.getString("dbPath"))

        // 4. Meal removal returns CoreFood removal operation ID and routes undo through biohack.undo
        val afterRevertRev = (undoEditRes as Result.Ok).value.revision
        val removeRes = FoodAdapter.applyMealAction(
            MealActionRequest(
                sessionId = "live",
                generation = 1L,
                dayISO = dayIso,
                zoneID = "UTC",
                operationId = "op_remove_l1",
                expectedRevision = afterRevertRev,
                mealId = "meal:2026-12-02:l1",
                action = MealAction.remove,
                targetDayISO = null,
            ),
        )
        val removeReceipt = (removeRes as Result.Ok).value
        assertEquals("meal-removal:l1", removeReceipt.undoToken)

        val undoRemoveRes = FoodAdapter.undoFoodOperation(
            sessionId = "live",
            generation = 1L,
            dayISO = dayIso,
            zoneID = "UTC",
            operationId = "op_undo_remove_l1",
            expectedRevision = removeReceipt.revision,
            undoToken = "meal-removal:l1",
        )
        assertTrue(undoRemoveRes is Result.Ok)
        assertEquals("meal-removal:l1", requireNotNull(lastBiohackUndoArgs).getString("operationId"))
        assertEquals(journalPath, requireNotNull(lastBiohackUndoArgs).getString("dbPath"))
    }
}
