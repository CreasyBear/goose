package com.noop.ui

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.platform.app.InstrumentationRegistry
import com.noop.QuickNoteModalHost
import com.noop.core.CoreFood
import com.noop.core.StorePort
import com.noop.corebridge.FoodAdapter
import com.noop.data.StoreWhoopDao
import com.noop.data.WhoopRepository
import com.noop.ui.designsystem.GooseTheme
import com.noop.ui.presenter.RouteOrigin
import java.io.File
import java.time.LocalDate
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class UnknownNoteIT {
    @get:Rule val compose = createComposeRule()

    @Test fun mixedReviewIdentifiesOmissionsAndBlocksBothActionsUntilEdited() {
        val repo = WhoopRepository(StoreWhoopDao(StorePort))
        val writes = AtomicInteger()
        try {
            FoodAdapter.runtimeAvailable = { true }
            FoodAdapter.runtimeCall = { op, _ ->
                when (op) {
                    "food.search" -> """{"items":[]}"""
                    "pk.catalog" -> """{"specs":[{"id":"caffeine","name":"Caffeine","unitFamily":"MASS","defaultRoute":"ORAL","defaultFormulation":"IMMEDIATE_RELEASE","model":{"halfLifeHours":5.5}}]}"""
                    "biohack.doseWrite", "food.quick" -> { writes.incrementAndGet(); null }
                    else -> null
                }
            }
            compose.setContent {
                GooseTheme {
                    QuickNoteModalHost(LocalDate.of(2026, 12, 22), RouteOrigin.journal, repo,
                        onOpenFoodCapture = {}, onDataMutated = { error("Unexpected write") },
                        onDismiss = { error("Review dismissed") })
                }
            }
            val field = compose.onNode(hasSetTextAction())
            val log = compose.onNodeWithTag("quick_note_confirm_cta")
            val confirm = compose.onNodeWithText("Confirm")
            val mixed = "120 mg caffeine and 250 mcg BPC-157 left thigh, after dinner"
            field.performTextInput(mixed)
            compose.waitUntil(8000) {
                compose.onAllNodesWithContentDescription("Remove Caffeine · 120 mg").fetchSemanticsNodes().isNotEmpty()
            }
            log.assertIsNotEnabled()
            confirm.assertIsNotEnabled()
            compose.onNodeWithText("Unrecognised", substring = true).assertExists()
            compose.onNodeWithText("250 mcg BPC-157 left thigh").assertExists()
            compose.onNodeWithText("after dinner").assertExists()
            compose.onNodeWithText("Stored on", substring = true).assertDoesNotExist()
            compose.onNodeWithText("Log on Tue 22 Dec", substring = true).assertExists()
            compose.onNodeWithText("Change").performScrollTo().performClick()
            field.assertIsFocused().assertTextEquals(mixed)
            field.performTextReplacement("120 mg caffeine")
            compose.waitUntil(8000) {
                compose.onAllNodes(hasText("Confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
            }
            log.assertIsEnabled()
            compose.onNodeWithText("Unrecognised").assertDoesNotExist()
            compose.onNodeWithContentDescription("Remove Caffeine · 120 mg").performScrollTo().performClick()
            log.assertIsNotEnabled()
            confirm.assertIsNotEnabled()
            assertEquals(0, writes.get())
        } finally {
            FoodAdapter.resetForTest()
        }
    }

    @Test fun lostReplyPreventsBothConfirmActionsFromResubmitting() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val repo = WhoopRepository(StoreWhoopDao(StorePort))
        val original = CoreFood.journal
        val calls = AtomicInteger()
        val refreshed = AtomicInteger()
        val dismissed = AtomicInteger()
        try {
            CoreFood.journal = { CoreFood.MealJournal(File(context.cacheDir, "unknown-note.sqlite").path) }
            FoodAdapter.runtimeCall = { op, _ ->
                if (op == "food.quick") calls.incrementAndGet()
                null
            }
            compose.setContent {
                GooseTheme {
                    QuickNoteModalHost(LocalDate.of(2026, 12, 19), RouteOrigin.journal, repo,
                        onOpenFoodCapture = {}, onDataMutated = { refreshed.incrementAndGet() },
                        onDismiss = { dismissed.incrementAndGet() })
                }
            }
            compose.onNode(hasSetTextAction()).performTextInput("275 kcal Gate oats")
            compose.waitUntil(8000) { compose.onAllNodes(hasText("Confirm") and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText("Confirm").performClick()
            compose.waitUntil(8000) { refreshed.get() == 1 }
            compose.onNodeWithText("Some items may have been saved.", substring = true).assertExists()
            compose.onNodeWithText("Confirm").assertIsNotEnabled()
            compose.onNodeWithTag("quick_note_confirm_cta").assertIsNotEnabled()
            assertEquals(0, dismissed.get())
            assertEquals(1, calls.get())
        } finally {
            CoreFood.journal = original
            FoodAdapter.resetForTest()
        }
    }
}
