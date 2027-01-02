package com.noop.ui.today

import com.noop.analytics.RestTraitLookup
import com.noop.data.GooseRepoHandle
import com.noop.data.GooseStoreGateway
import com.noop.data.MetricSeriesRow
import com.noop.data.SleepNeed
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.domain.DatasetKey
import com.noop.ui.designsystem.components.GooseShown
import java.lang.reflect.Proxy
import java.time.LocalDate
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The sleep need read with a day: that day's own, else the newest of the three nights before it; four nights back, a
 * stored 0 or a later night gives none.
 */
class TodaySleepNeedTest {
    /** A Tuesday. */
    private val day = LocalDate.of(2026, 12, 15)

    private fun entry(night: LocalDate, needMin: Double, deviceId: String = "my-whoop-noop") =
        MetricSeriesRow(deviceId, night.toString(), RestTraitLookup.NEED_KEY, needMin)

    /**
     * A store holding [rows] in its `metricSeries` table, answering the DAO's `metricSeries(deviceId, key, from, to)`
     * query the way Room does (that id and key, `from <= day <= to`, by day); every other DAO call is empty.
     */
    private fun store(rows: List<MetricSeriesRow>): GooseRepoHandle {
        val dao = Proxy.newProxyInstance(WhoopDao::class.java.classLoader, arrayOf(WhoopDao::class.java)) { _, m, args ->
            when (m.name) {
                "metricSeries" -> {
                    val (deviceId, key, from, to) = args!!.take(4).map { it as String }
                    rows.filter { it.deviceId == deviceId && it.key == key && it.day >= from && it.day <= to }.sortedBy { it.day }
                }
                else -> when (m.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    Double::class.javaPrimitiveType -> 0.0
                    List::class.java -> emptyList<Any>()
                    else -> null
                }
            }
        } as WhoopDao
        val repo = WhoopRepository(dao)
        return GooseRepoHandle { repo }
    }

    private fun read(rows: List<MetricSeriesRow>, strapId: String = "whoop-a1"): SleepNeed? =
        runBlocking { GooseStoreGateway.readSleepNeed(store(rows), strapId, day) }

    /** Today's Sleep row on a day with [need]. */
    private fun sleepRow(need: SleepNeed?): TodayMetric {
        val golden = TodayTestDay.golden("00_zero_compounds")
        val snapshot = TodayGolden.snapshot(golden).let { it.copy(day = it.day!!.copy(sleepMinutes = 432.0), sleepNeed = need) }
        return TodayMetrics.rows(TodayGolden.facts(golden, snapshot)).single { it.kind == TodayMetricKind.Sleep }
    }

    @Test
    fun theSameNightsNeedIsUsed() {
        val need = SleepNeed.pick(listOf(entry(day.minusDays(1), 455.0), entry(day, 470.0)), day)
        assertEquals(SleepNeed(470.0, day, carried = false), need)
    }

    @Test
    fun aNeedOneNightBackIsCarried() {
        val need = SleepNeed.pick(listOf(entry(day.minusDays(1), 455.0)), day)
        assertEquals(SleepNeed(455.0, day.minusDays(1), carried = true), need)
    }

    @Test
    fun aNeedThreeNightsBackIsTheOldestThatIsCarried() {
        val need = SleepNeed.pick(listOf(entry(day.minusDays(3), 480.0)), day)
        assertEquals(SleepNeed(480.0, day.minusDays(3), carried = true), need)
        // The newest of the three nights wins.
        assertEquals(SleepNeed(462.0, day.minusDays(2), carried = true),
            SleepNeed.pick(listOf(entry(day.minusDays(3), 480.0), entry(day.minusDays(2), 462.0)), day))
    }

    @Test
    fun aNeedFourNightsBackIsNoNeed() {
        val need = SleepNeed.pick(listOf(entry(day.minusDays(4), 480.0)), day)
        assertNull(need)
    }

    @Test
    fun aStoredZeroIsNoNeed() {
        assertNull(SleepNeed.pick(listOf(entry(day, 0.0)), day))
        assertNull(SleepNeed.pick(listOf(entry(day.minusDays(1), Double.NaN)), day))
        // A stored 0 counts as none, so an earlier real need within three nights is carried in its place.
        assertEquals(SleepNeed(455.0, day.minusDays(1), carried = true),
            SleepNeed.pick(listOf(entry(day.minusDays(1), 455.0), entry(day, 0.0)), day))
    }

    @Test
    fun aLaterNightsNeedIsNeverUsed() {
        assertNull(SleepNeed.pick(listOf(entry(day.plusDays(1), 470.0)), day))
        assertEquals(SleepNeed(455.0, day.minusDays(1), carried = true),
            SleepNeed.pick(listOf(entry(day.minusDays(1), 455.0), entry(day.plusDays(1), 470.0)), day))
    }

    /** Today's row is the time asleep. The need is on the Sleep page, and with none the row stands as it is. */
    @Test
    fun theSleepRowIsTheTimeAsleepWithOrWithoutANeed() {
        for (need in listOf(null, SleepNeed(455.0, day.minusDays(1), carried = true))) {
            val row = sleepRow(need)
            assertEquals("7h 12m", (row.shown as GooseShown.Value).readout.text)
            assertEquals(432.0, row.track.marker!!, 0.0)
        }
    }

    @Test
    fun theReadTakesTheStoredNeedOfTheDayItself() {
        assertEquals(SleepNeed(470.0, day, carried = false),
            read(listOf(entry(day.minusDays(2), 455.0, "whoop-a1-noop"), entry(day, 470.0, "whoop-a1-noop"))))
    }

    @Test
    fun theReadCarriesARealNeedThreeNightsBack() {
        assertEquals(SleepNeed(480.0, day.minusDays(3), carried = true), read(listOf(entry(day.minusDays(3), 480.0, "whoop-a1-noop"))))
    }

    @Test
    fun theReadGivesNoNeedAfterAGapOfFourNights() {
        // Stored four and five nights back only: outside the window the read asks the store for.
        assertNull(read(listOf(entry(day.minusDays(4), 480.0, "whoop-a1-noop"), entry(day.minusDays(5), 490.0, "my-whoop-noop"))))
        assertNull("no rows at all is no need, never the 8-hour cold start", read(emptyList()))
    }

    @Test
    fun theReadTreatsAStoredZeroAsNoNeed() {
        assertNull(read(listOf(entry(day, 0.0, "whoop-a1-noop"))))
        // The day's stored 0 is no need, so the real need two nights back is carried, and said.
        assertEquals(SleepNeed(462.0, day.minusDays(2), carried = true),
            read(listOf(entry(day, 0.0, "whoop-a1-noop"), entry(day.minusDays(2), 462.0, "whoop-a1-noop"))))
    }

    @Test
    fun theActiveStrapsStoredNeedWinsANightOverTheCanonicalImports() {
        val rows = listOf(entry(day, 470.0, "whoop-a1-noop"), entry(day, 440.0, "my-whoop-noop"), entry(day.minusDays(1), 455.0, "my-whoop-noop"))
        assertEquals(SleepNeed(470.0, day, carried = false), read(rows))
        assertEquals("the canonical import's need is read too", SleepNeed(455.0, day.minusDays(1), carried = true),
            read(listOf(entry(day.minusDays(1), 455.0, "my-whoop-noop"))))
    }

    @Test
    fun aReloadNeverKeepsAnEarlierSnapshotsNeed() {
        val key = DatasetKey("whoop-mg-1", "today", day.toString(), "UTC", 1L)
        val earlier = mergeTodayHeroSnapshot(null, key, day, TodayHeroLoadResult(null, emptyMap(), null, null, sleepNeed = SleepNeed(470.0, day, carried = false)))
        assertEquals(470.0, earlier.sleepNeed!!.minutes, 0.0)
        val reloaded = mergeTodayHeroSnapshot(earlier, key.copy(revision = 2L), day, TodayHeroLoadResult(null, emptyMap(), null, null))
        assertNull("the store has no need now, so the page shows none", reloaded.sleepNeed)
    }
}
