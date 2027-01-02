package com.noop.ui.biohack

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.noop.ui.designsystem.GooseTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A host without a journal must show a failed read, including after Try again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w412dp-h915dp-xxhdpi")
class CalendarReadFailureTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedRecipesDoNotPromiseTheRowsAreIntact() {
        compose.setContent { GooseTheme { RecipesPage({}, {}, null, {}, {}) } }
        checkRetry("Your recipes did not load")
    }

    @Test fun failedCompoundsDoNotPromiseTheRowsAreIntact() {
        compose.setContent { GooseTheme { CompoundsPage({}, {}, {}) } }
        checkRetry("Your compounds did not load")
    }

    @Test fun retryDoesNotPromiseIntactDosesOrAnEmptySchedule() {
        compose.setContent {
            GooseTheme {
                CalendarPage(CalendarLinks({}, {}, { _, _ -> }, {}, {}))
            }
        }
        checkRetry("The calendar did not load")
        compose.onNodeWithText("A day with no mark had nothing due").assertDoesNotExist()
        compose.onNodeWithText("Nothing was due.").assertDoesNotExist()
    }

    private fun checkRetry(title: String) {
        fun failed() {
            compose.waitUntil(5_000) { compose.onAllNodesWithText(title).fetchSemanticsNodes().isNotEmpty() }
            compose.onNodeWithText(title).assertIsDisplayed()
            compose.onNodeWithText("Try again").assertIsDisplayed()
        }
        failed()
        compose.onNodeWithText("Try again").performClick()
        failed()
        compose.onNodeWithText("They are still there", substring = true).assertDoesNotExist()
    }
}
