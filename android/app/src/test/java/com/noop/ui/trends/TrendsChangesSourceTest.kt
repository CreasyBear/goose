package com.noop.ui.trends

import android.app.Application
import com.noop.core.CoreRead
import com.noop.ui.today.buildSampleFixture
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class TrendsChangesSourceTest {
    private val anchor = LocalDate.of(2026, 12, 8)
    private val fixture by lazy { buildSampleFixture(anchor, ZoneId.of("Australia/Perth")) }

    @Test fun ephemeralChangesUseOnlyTheAvailableFixtureDays() {
        for (days in listOf(7, 30)) {
            val result = requireNotNull(trendsChanges(anchor, days, fixture) { error("Opened process store") })
            val reading = result.getValue(CoreRead.Metric.Hrv.key)
            val earlier = if (days == 7) 30 else 60
            val values = fixture.days.map { it.hrv }
            val recentMean = values.takeLast(days).average()
            val earlierMean = values.dropLast(days).takeLast(earlier).average()
            assertEquals(days, reading.recent.days)
            assertEquals(earlier, reading.earlier.days)
            assertEquals(recentMean, requireNotNull(reading.recent.mean), 1e-9)
            assertEquals(earlierMean, requireNotNull(reading.earlier.mean), 1e-9)
            assertEquals(recentMean - earlierMean, requireNotNull(reading.change), 1e-9)
        }
    }

    @Test fun sparseFixtureDoesNotFallBackToAStoreOrInventAPriorMean() {
        val short = fixture.copy(days = fixture.days.takeLast(9))
        val answer = requireNotNull(trendsChanges(anchor, 7, short) { error("Read across sources") })
        val hrv = answer.getValue(CoreRead.Metric.Hrv.key)
        assertEquals(2, hrv.earlier.days)
        assertNull(hrv.earlier.mean)
        assertNull(hrv.change)
    }

    @Test fun outsideTheTemporaryHarnessTheProcessReaderOwnsTheAnswer() {
        val processAnswer = emptyMap<String, CoreRead.MonthChange>()
        assertSame(processAnswer, trendsChanges(anchor, 7, null) { processAnswer })
        assertNull(trendsChanges(anchor, 30, null) { null })
    }
}
