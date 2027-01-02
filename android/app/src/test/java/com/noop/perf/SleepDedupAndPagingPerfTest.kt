package com.noop.perf

import com.noop.data.SleepSession
import com.noop.data.WhoopDao
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/**
 * W6.2 P05 — History completeness & sleep/workout merge complexity guards.
 *
 * Covers:
 *  1. Exact semantic parity between production O(N log N) [WhoopRepository.dedupSleepBlocks]
 *     and an independent brute-force O(N^2) oracle across naps, split nights, edited nights,
 *     adjusted onsets, strict `> 50%` overlap boundary, multi-day overlaps, and multi-device unions.
 *  2. Deterministic comparison-count bounds via [WhoopRepository.dedupSleepBlocksWithStats]:
 *     `comparisons <= 32 * S` and normalized `3650 / 1000` growth ratio `<= 4.5`.
 *  3. Keyset pagination completeness (`F05` / `F12`) at 3,999 / 4,000 / 4,001 / 7,300 sleep blocks
 *     and 500 / 501 / 4,001 workouts including same-start distinct-sport ties across page edges.
 */
class SleepDedupAndPagingPerfTest {

    /** Independent O(N^2) reference oracle matching the exact original dedupSleepBlocks contract. */
    private fun bruteForceDedupOracle(sessions: List<SleepSession>): List<SleepSession> {
        val seen = HashSet<Pair<Long, Long>>()
        val kept = ArrayList<SleepSession>()
        for (session in sessions) {
            if (!seen.add(session.startTs to session.endTs)) continue
            val duplicate = kept.any { other ->
                if (session.deviceId == other.deviceId) return@any false
                val overlap = minOf(session.endTs, other.endTs) -
                    maxOf(session.effectiveStartTs, other.effectiveStartTs)
                val duration = session.endTs - session.effectiveStartTs
                val otherDuration = other.endTs - other.effectiveStartTs
                duration > 0L && otherDuration > 0L &&
                    overlap > duration / 2L && overlap > otherDuration / 2L
            }
            if (!duplicate) kept.add(session)
        }
        return kept
    }

    private fun sleepBlock(
        device: String,
        start: Long,
        end: Long,
        edited: Boolean = false,
        adjusted: Long? = null,
    ) = SleepSession(
        deviceId = device,
        startTs = start,
        endTs = end,
        userEdited = edited,
        startTsAdjusted = adjusted,
    )

    @Test
    fun parityAgainstBruteForceOracleOnEdgeCasesAndExactHalfBoundary() {
        val base = 1_451_606_400L // 2016-01-01T00:00:00Z
        val inputs = listOf(
            // Main night on active source
            sleepBlock("synthetic-active", base, base + 28_800L),
            // Exact duplicate key on canonical -> dropped by exact-key set
            sleepBlock("my-whoop", base, base + 28_800L),
            // Near-duplicate shifted by +300s -> >50% overlap of both -> dropped
            sleepBlock("my-whoop", base + 300L, base + 29_100L),
            // Nap inside main night (3600s inside 28800s -> <=50% of night) -> KEPT
            sleepBlock("my-whoop", base + 10_000L, base + 13_600L),
            // Same-source split block overlapping >50% -> KEPT (same deviceId never collapses)
            sleepBlock("synthetic-active", base + 600L, base + 28_200L),
            // Strict half-overlap boundary: duration=1000, overlap=500 (500 > 500 is FALSE) -> BOTH KEPT
            sleepBlock("synthetic-active", base + 100_000L, base + 101_000L),
            sleepBlock("my-whoop", base + 100_500L, base + 101_500L),
            // Strict >50% overlap: duration=1000, overlap=501 (501 > 500 is TRUE) -> SECOND DROPPED
            sleepBlock("synthetic-active", base + 200_000L, base + 201_000L),
            sleepBlock("my-whoop", base + 200_499L, base + 201_499L),
            // Adjusted onset shifts effectiveStartTs so overlap exceeds 50%
            sleepBlock("synthetic-active", base + 300_000L, base + 320_000L, edited = true, adjusted = base + 310_000L),
            sleepBlock("my-whoop", base + 310_100L, base + 319_900L),
            // Degenerate zero-duration block -> kept, never collapses anything
            sleepBlock("synthetic-active", base + 400_000L, base + 400_000L),
            sleepBlock("my-whoop", base + 399_000L, base + 401_000L),
            // Multi-day long overlap adversary (cross-midnight / multi-day span)
            sleepBlock("synthetic-active", base + 500_000L, base + 700_000L),
            sleepBlock("my-whoop", base + 520_000L, base + 690_000L),
            // Unsorted earlier block arriving late (tests input-order first-kept preservation)
            sleepBlock("my-whoop", base - 86_400L, base - 57_600L),
            sleepBlock("synthetic-active", base - 86_300L, base - 57_500L),
        )

        val expected = bruteForceDedupOracle(inputs)
        val actual = WhoopRepository.dedupSleepBlocks(inputs)
        assertEquals("AVL interval dedup must match brute-force oracle tuple-for-tuple", expected, actual)
    }

    private fun buildSparseMultiYearSleeps(days: Int): List<SleepSession> {
        val base = 1_451_606_400L
        val out = ArrayList<SleepSession>(days * 4)
        // Active lane first (recent + overlapping nights), canonical lane second (full D days, night + nap)
        for (d in 0 until days) {
            val dayStart = base + d * 86_400L
            out += sleepBlock("synthetic-active", dayStart - 3_600L, dayStart + 7 * 3_600L)
            out += sleepBlock("synthetic-active", dayStart + 13 * 3_600L, dayStart + 13 * 3_600L + 2_700L)
        }
        for (d in 0 until days) {
            val dayStart = base + d * 86_400L
            out += sleepBlock("my-whoop", dayStart - 3_420L, dayStart + 7 * 3_600L + 120L)
            out += sleepBlock("my-whoop", dayStart + 13 * 3_600L + 60L, dayStart + 13 * 3_600L + 2_760L)
        }
        return out
    }

    @Test
    fun deterministicComparisonBudgetAndLinearScaling1000dVs3650d() {
        // Single-source 3,650d (7,300 blocks) -> ZERO overlap comparisons!
        val singleSource3650 = (0 until 3650).flatMap { d ->
            val t = 1_451_606_400L + d * 86_400L
            listOf(
                sleepBlock("my-whoop", t - 3_600L, t + 25_200L),
                sleepBlock("my-whoop", t + 46_800L, t + 49_500L),
            )
        }
        val (keptSingle, cmpSingle) = WhoopRepository.dedupSleepBlocksWithStats(singleSource3650)
        assertEquals(7_300, keptSingle.size)
        assertEquals("Single-source history must perform zero cross-source comparisons", 0L, cmpSingle)

        // Multi-source 1,000d vs 3,650d
        val s1000 = buildSparseMultiYearSleeps(1000)
        val s3650 = buildSparseMultiYearSleeps(3650)
        val (kept1000, cmp1000) = WhoopRepository.dedupSleepBlocksWithStats(s1000)
        val (kept3650, cmp3650) = WhoopRepository.dedupSleepBlocksWithStats(s3650)

        assertEquals(2000, kept1000.size)
        assertEquals(7300, kept3650.size)
        assertTrue(
            "D=1000 comparisons ($cmp1000) must be <= 32 * S (${32L * s1000.size})",
            cmp1000 <= 32L * s1000.size,
        )
        assertTrue(
            "D=3650 comparisons ($cmp3650) must be <= 32 * S (${32L * s3650.size})",
            cmp3650 <= 32L * s3650.size,
        )
        val growthRatio = cmp3650.toDouble() / maxOf(1L, cmp1000).toDouble()
        assertTrue(
            "3650/1000 comparison growth ratio ($growthRatio) must stay <= 4.5 (quadratic would be ~13.3x)",
            growthRatio <= 4.5,
        )

        // Parity check on a deterministic 120-day slice against brute-force oracle
        val s120 = buildSparseMultiYearSleeps(120)
        assertEquals(bruteForceDedupOracle(s120), WhoopRepository.dedupSleepBlocks(s120))
    }

    private fun fakePagingDao(
        sleeps: List<SleepSession>,
        workouts: List<WorkoutRow>,
    ): WhoopDao {
        val sortedSleeps = sleeps.sortedBy { it.startTs }
        // Exact match to production SQL ORDER BY startTs ASC, sport ASC
        val sortedWorkouts = workouts.sortedWith(compareBy<WorkoutRow> { it.startTs }.thenBy { it.sport })
        return Proxy.newProxyInstance(
            WhoopDao::class.java.classLoader,
            arrayOf(WhoopDao::class.java),
        ) { _, method, args ->
            when (method.name) {
                "sleepSessions" -> {
                    val dev = args[0] as String
                    val from = args[1] as Long
                    val to = args[2] as Long
                    val limit = args[3] as Int
                    sortedSleeps.filter { it.deviceId == dev && it.startTs in from..to }.take(limit)
                }
                "workouts" -> {
                    val dev = args[0] as String
                    val from = args[1] as Long
                    val to = args[2] as Long
                    val limit = args[3] as Int
                    sortedWorkouts.filter { it.deviceId == dev && it.startTs in from..to }.take(limit)
                }
                "workoutsPage" -> {
                    val dev = args[0] as String
                    val afterTs = args[1] as Long
                    val afterSport = args[2] as String
                    val to = args[3] as Long
                    val limit = args[4] as Int
                    sortedWorkouts.filter {
                        it.deviceId == dev &&
                            it.startTs <= to &&
                            (it.startTs > afterTs || (it.startTs == afterTs && it.sport > afterSport))
                    }.take(limit)
                }
                "pairedDevices" -> emptyList<Any>()
                else -> throw UnsupportedOperationException("Unexpected DAO call in paging test: ${method.name}")
            }
        } as WhoopDao
    }

    @Test
    fun sleepKeysetPagingNeverClipsAt4000AndExhausts7300Blocks() = runTest {
        val base = 1_451_606_400L
        for (total in listOf(3_999, 4_000, 4_001, 7_300)) {
            val all = (0 until total).map { i ->
                sleepBlock("my-whoop", base + i * 43_200L, base + i * 43_200L + 21_600L)
            }
            val repo = WhoopRepository(fakePagingDao(sleeps = all, workouts = emptyList()))
            val fetched = repo.sleepSessionsPaged(
                deviceId = "my-whoop",
                from = base,
                to = base + total * 43_200L,
                pageSize = 1000,
            )
            assertEquals("Complete history required at total=$total", total, fetched.size)
            assertEquals("Oldest block preserved at total=$total", all.first().startTs, fetched.first().startTs)
            assertEquals("Newest block preserved at total=$total", all.last().startTs, fetched.last().startTs)
        }
    }

    @Test
    fun workoutCompositeKeysetPagingHandlesSameStartSportsAcross500And4001Boundaries() = runTest {
        val base = 1_451_606_400L
        val all = ArrayList<WorkoutRow>()
        // Create 4,005 workouts including same-startTs pairs straddling exact 500/501 and 1000/1001 boundaries
        var idx = 0
        var ts = base
        while (idx < 4_005) {
            all += WorkoutRow(
                deviceId = "my-whoop",
                startTs = ts,
                endTs = ts + 1_800L,
                sport = "Running",
                source = "my-whoop",
            )
            idx++
            if (idx == 500 || idx == 1000 || idx == 4000) {
                // Adversarial same-startTs distinct sport right at the page boundary
                all += WorkoutRow(
                    deviceId = "my-whoop",
                    startTs = ts,
                    endTs = ts + 1_200L,
                    sport = "Strength",
                    source = "my-whoop",
                )
                idx++
            }
            ts += 86_400L
        }
        val repo = WhoopRepository(fakePagingDao(sleeps = emptyList(), workouts = all))
        val fetched = repo.workoutsPaged(
            deviceId = "my-whoop",
            from = base,
            to = ts + 86_400L,
            pageSize = 500,
        )
        assertEquals("Zero lost or duplicated rows across 500/4001 page edges", all.size, fetched.size)
        assertEquals(
            all.map { it.startTs to it.sport },
            fetched.map { it.startTs to it.sport },
        )
    }

    @Test
    fun workoutCompositeKeysetHandlesFullTiePageUpperBoundTieEmptyPageAndExplicitMaxPagesFailure() = runTest {
        val t0 = 1_700_000_000L

        // 1. Full-tie-page: 12 rows all sharing identical startTs = t0, pageSize = 4 (3 full pages + empty terminator)
        val fullTieRows = (0 until 12).map { i ->
            WorkoutRow("my-whoop", t0, t0 + 600L, "Sport_%02d".format(i), "my-whoop")
        }
        val repoFullTie = WhoopRepository(fakePagingDao(sleeps = emptyList(), workouts = fullTieRows))
        val fetchedTie = repoFullTie.workoutsPaged("my-whoop", from = t0, to = t0, pageSize = 4, maxPages = 10)
        assertEquals(fullTieRows.map { it.startTs to it.sport }, fetchedTie.map { it.startTs to it.sport })

        // 2. Upper-bound-tie: rows before `to` plus 6 rows tied AT exact upper bound `to`, straddling pageSize = 4
        val upperTieTs = t0 + 86_400L
        val upperTieRows = listOf(
            WorkoutRow("my-whoop", t0, t0 + 600L, "Cycling", "my-whoop"),
            WorkoutRow("my-whoop", t0 + 100L, t0 + 700L, "Running", "my-whoop"),
        ) + (0 until 6).map { i ->
            WorkoutRow("my-whoop", upperTieTs, upperTieTs + 600L, "Tie_%02d".format(i), "my-whoop")
        }
        val repoUpperTie = WhoopRepository(fakePagingDao(sleeps = emptyList(), workouts = upperTieRows))
        val fetchedUpper = repoUpperTie.workoutsPaged("my-whoop", from = t0, to = upperTieTs, pageSize = 4, maxPages = 10)
        assertEquals(
            "All upper-bound tied rows must be returned across page boundary",
            upperTieRows.map { it.startTs to it.sport },
            fetchedUpper.map { it.startTs to it.sport },
        )

        // 3. Empty-page (0 rows) and exact pageSize multiple (8 rows, pageSize = 4, maxPages = 2 -> exact fit!)
        val emptyRepo = WhoopRepository(fakePagingDao(sleeps = emptyList(), workouts = emptyList()))
        assertEquals(emptyList<WorkoutRow>(), emptyRepo.workoutsPaged("my-whoop", from = t0, to = upperTieTs, pageSize = 4))

        val exactMultiple = repoUpperTie.workoutsPaged("my-whoop", from = t0, to = upperTieTs, pageSize = 4, maxPages = 2)
        assertEquals(8, exactMultiple.size)

        // 4. Later-row falsifier: maxPages exhausted with 1 remaining row MUST throw explicitly (no silent truncation!)
        val nineRows = upperTieRows + WorkoutRow("my-whoop", upperTieTs + 10L, upperTieTs + 700L, "Yoga", "my-whoop")
        val repoOverflow = WhoopRepository(fakePagingDao(sleeps = emptyList(), workouts = nineRows))
        var threw = false
        try {
            repoOverflow.workoutsPaged("my-whoop", from = t0, to = upperTieTs + 100L, pageSize = 4, maxPages = 2)
        } catch (e: IllegalStateException) {
            threw = e.message?.contains("refusing silent truncation") == true
        }
        assertTrue("maxPages exhaustion with remaining rows must throw explicitly", threw)
    }
}
