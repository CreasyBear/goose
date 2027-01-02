package com.noop.ui.goose


import com.noop.ui.presenter.followToday
import com.noop.core.ActivitySuggestions
import com.noop.ui.device.ActivitySubmission
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WayOutBehaviour2Test {
    @Test
    fun selectedDayFollowsTodayOnlyWhenItWasToday() {
        assertEquals(20_001L, followToday(selectedEpochDay = 20_000, oldToday = 20_000, newToday = 20_001))
        assertEquals(19_990L, followToday(selectedEpochDay = 19_990, oldToday = 20_000, newToday = 20_001))
        assertEquals(19_999L, followToday(selectedEpochDay = 20_000, oldToday = 20_000, newToday = 19_999))
        assertEquals(19_999L, followToday(selectedEpochDay = 20_000, oldToday = 19_999, newToday = 19_999))
    }

    @Test
    fun failedActivityWriteKeepsTheSheetOpenWithAPlainMessage() = runBlocking {
        val submission = ActivitySubmission()
        var closed = false
        submission.submit({ closed = true }) { ActivitySuggestions.Outcome.NotSaved }
        assertFalse(closed)
        assertEquals("The activity was not saved. Retry when ready.", submission.error)
        submission.submit({ closed = true }) { ActivitySuggestions.Outcome.Saved }
        assertTrue(closed)
        assertNull(submission.error)
    }
}
