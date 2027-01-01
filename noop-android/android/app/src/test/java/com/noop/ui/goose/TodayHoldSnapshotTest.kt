package com.noop.ui.goose

import com.noop.ui.presenter.TodayCachedState
import com.noop.ui.presenter.putToday

import com.noop.data.GooseScreenSnapshotCache

import com.noop.domain.DatasetKey


import com.noop.ui.biohack.GoosePkActivityRowModel
import com.noop.ui.today.GooseTodaySnapshot
import com.noop.ui.today.TodayHeroCommitToken
import com.noop.biohack.PkPendingScheduleItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Test
import java.time.LocalDate
import com.noop.ui.today.TodayHeroLoadResult
import com.noop.ui.today.TodaySecondaryLoadResult
import com.noop.ui.today.holdTodaySnapshot
import com.noop.ui.today.mergeTodayHeroSnapshot
import com.noop.ui.today.mergeTodaySecondarySnapshot

/** Logging a dose bumps the snapshot key; Today must not render the hero-only cache entry over its full list. */
class TodayHoldSnapshotTest {
    private val date = LocalDate.of(2026, 12, 5)
    private val key = DatasetKey("whoop-mg-1", "today", date.toString(), "Asia/Singapore", 3L)
    private val due = PkPendingScheduleItem(
        "s", "slot", "tirzepatide", "Tirzepatide",
        com.noop.biohack.pk.DoseQuantity(5.0, com.noop.biohack.pk.DoseUnit.entries.first { it.symbol == "mg" }),
        300, 0, "", com.noop.biohack.pk.Route.SUBCUTANEOUS,
        com.noop.biohack.pk.Formulation.IMMEDIATE_RELEASE, 120.0,
        phase = com.noop.core.CoreBiohack.DueSlotPhase.DUE,
    )
    private fun dose(id: String) = GoosePkActivityRowModel(id, "caffeine", 900, "Coffee", "", "")
    private fun entries(s: GooseTodaySnapshot) = s.todayPkActivities.size + s.pendingSchedules.size

    private val mounted = GooseTodaySnapshot(
        datasetKey = key, date = date, day = null, baselines = emptyMap(), hrPoints = emptyList(), journalCount = 3,
        provenance = null, chargeProvenance = null, bedtimeEpochSec = 1718L,
        todayPkActivities = listOf(dose("caf1"), dose("caf2")), pendingSchedules = listOf(due),
    )
    private val heroOnly = mergeTodayHeroSnapshot(null, key.copy(revision = 4L), date, TodayHeroLoadResult(null, emptyMap(), null, null))

    @Test fun aHeroOnlyCacheHitKeepsTheMountedDosesJournalAndFood() {
        val held = holdTodaySnapshot(mounted, TodayCachedState(heroOnly, null, null, secondaryComplete = false))
        assertEquals(entries(mounted), entries(held))
        assertEquals(3, held.journalCount)
        assertEquals(1718L, held.bedtimeEpochSec)
        // Then Stage 2 lands the new complete list: the logged dose replaces the due row.
        val next = mergeTodaySecondarySnapshot(held, date, key, TodaySecondaryLoadResult(
            journalCount = 3, bedtimeEpochSec = 1718L, todayPkActivities = listOf(dose("tz"), dose("caf1"), dose("caf2")),
        ))!!
        assertEquals(3, entries(next))
    }

    @Test fun aCompleteCacheHitIsUsedAsIs() {
        val complete = TodayCachedState(heroOnly, null, null, secondaryComplete = true)
        assertSame(heroOnly, holdTodaySnapshot(mounted, complete))
    }

    @Test fun withNothingMountedTheHeroIsShown() {
        assertEquals(heroOnly, holdTodaySnapshot(null, TodayCachedState(heroOnly, null, null, secondaryComplete = false)))
    }

    @Test fun aDoseWriteBeforeTheTickCatchesUpDoesNotCacheTheOldListAsComplete() {
        val before = GooseScreenSnapshotCache.Key("today", "", date.toEpochDay(), true, "Asia/Singapore", "s", 3L, 7L, 0L, 0L, "")
        val after = before.copy(biohackGeneration = 8L) // the dose write: core revision and refresh tick unchanged
        val lastSecondary = TodayHeroCommitToken(key, refreshTick = 0, sleepSettled = true, snapshotKey = before)
        val next = TodayHeroCommitToken(key, refreshTick = 0, sleepSettled = true, snapshotKey = after)
        assertNotEquals(lastSecondary, next)
        // Stage 1 caches the hero with the secondary token only when it matches, exactly as rememberTodaySnapshot does.
        val cache = GooseScreenSnapshotCache(clockMs = { 0L })
        cache.putToday(after, mounted, next, next.takeIf { lastSecondary == next })
        assertFalse(cache.peek<TodayCachedState>(after)!!.value.secondaryComplete)
    }
}
