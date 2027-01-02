package com.noop.ui

import com.noop.domain.WorkoutEditing
import com.noop.domain.WorkoutFilter
import com.noop.domain.WorkoutSource
import com.noop.data.DismissedWorkout
import com.noop.data.WorkoutRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the pure workout-editing logic (manual add/edit, detected-bout re-label / dismiss). Kotlin
 * mirror of the macOS WorkoutSourceTests case-for-case: source classification, the durable
 * dismissed-marker filter that keeps a re-detected bout hidden (#107), manual-row validation, and
 * field preservation on edit.
 */
class WorkoutEditingTest {

    private fun row(
        deviceId: String,
        start: Long,
        end: Long,
        sport: String,
        source: String,
        avgHr: Int? = null,
        maxHr: Int? = null,
        strain: Double? = null,
    ) = WorkoutRow(
        deviceId = deviceId, startTs = start, endTs = end, sport = sport, source = source,
        durationS = (end - start).toDouble(), energyKcal = null, avgHr = avgHr, maxHr = maxHr,
        strain = strain,
    )

    // MARK: - classify

    @Test
    fun classify_ordersNoopBeforeWhoop() {
        // "my-whoop-noop" contains "whoop" — the -noop suffix MUST win, else a detected bout would
        // classify as imported WHOOP and become un-dismissable.
        assertEquals(WorkoutSource.DETECTED, WorkoutEditing.classify("my-whoop-noop"))
        assertEquals(WorkoutSource.WHOOP, WorkoutEditing.classify("whoop"))
        assertEquals(WorkoutSource.MANUAL, WorkoutEditing.classify("manual"))
        assertEquals(WorkoutSource.LIFTING, WorkoutEditing.classify("lifting"))
        assertEquals(WorkoutSource.ACTIVITY_FILE, WorkoutEditing.classify("activity-file"))
        assertEquals(WorkoutSource.APPLE, WorkoutEditing.classify("apple-health"))
        assertEquals(WorkoutSource.APPLE, WorkoutEditing.classify("Apple Health"))
    }

    @Test
    fun displaySport_renamesDetectedToken() {
        assertEquals("Activity", WorkoutEditing.displaySport("detected"))
        assertEquals("Running", WorkoutEditing.displaySport("Running"))
    }

    // MARK: - dismissed markers (durable #107 filter)

    @Test
    fun isDismissed_onlyHidesOverlappingDetectedRows() {
        val markers = listOf(DismissedWorkout("my-whoop-noop", 1000, 2000))
        val detectedOverlap = row("my-whoop-noop", 1500, 2500, "detected", "my-whoop-noop")
        val detectedClear = row("my-whoop-noop", 3000, 4000, "detected", "my-whoop-noop")
        val manualOverlap = row("my-whoop", 1500, 2500, "Running", "manual")
        assertTrue(WorkoutEditing.isDismissed(detectedOverlap, markers))
        assertFalse(WorkoutEditing.isDismissed(detectedClear, markers))
        // A manual (or imported) row is NEVER auto-hidden by a marker — only detected bouts.
        assertFalse(WorkoutEditing.isDismissed(manualOverlap, markers))
    }

    @Test
    fun isDismissed_survivesStartTsDrift() {
        // A re-detected bout whose boundary drifted a little still overlaps the dismissed span.
        val markers = listOf(DismissedWorkout("my-whoop-noop", 1000, 2000))
        val drifted = row("my-whoop-noop", 1040, 2030, "detected", "my-whoop-noop")
        assertTrue(WorkoutEditing.isDismissed(drifted, markers))
    }

    @Test
    fun filterDismissed_removesOnlyMarkedDetected() {
        val detectedA = row("my-whoop-noop", 1000, 2000, "detected", "my-whoop-noop")
        val detectedB = row("my-whoop-noop", 3000, 4000, "detected", "my-whoop-noop")
        val imported = row("my-whoop", 1000, 2000, "Running", "whoop")
        val markers = listOf(WorkoutEditing.dismissedMarker(detectedA))
        val out = WorkoutEditing.filterDismissed(listOf(detectedA, detectedB, imported), markers)
        // detectedA is hidden; detectedB and the imported row survive.
        assertEquals(listOf(detectedB, imported), out)
    }

    @Test
    fun filterDismissed_noMarkers_isIdentity() {
        val rows = listOf(row("my-whoop-noop", 1000, 2000, "detected", "my-whoop-noop"))
        assertEquals(rows, WorkoutEditing.filterDismissed(rows, emptyList()))
    }

    @Test
    fun dismissedMarker_capturesSpan() {
        val r = row("my-whoop-noop", 1_700_000_000, 1_700_003_600, "detected", "my-whoop-noop")
        val m = WorkoutEditing.dismissedMarker(r)
        assertEquals(DismissedWorkout("my-whoop-noop", 1_700_000_000, 1_700_003_600), m)
    }

    // MARK: - cross-source dedup (#687)

    // A live strap session: HR trace, peak, strain, zones, distance, energy all captured.
    private fun richRow(start: Long, end: Long, sport: String, source: String) = WorkoutRow(
        deviceId = "my-whoop", startTs = start, endTs = end, sport = sport, source = source,
        durationS = (end - start).toDouble(), energyKcal = 600.0, avgHr = 150, maxHr = 178,
        strain = 14.0, distanceM = 10_000.0, zonesJSON = "{\"z1\":10}",
    )

    // A thin Health Connect / Apple import: only duration + calories.
    private fun thinImport(start: Long, end: Long, sport: String, source: String) = WorkoutRow(
        deviceId = "health-connect", startTs = start, endTs = end, sport = sport, source = source,
        durationS = (end - start).toDouble(), energyKcal = 590.0,
    )

    @Test
    fun sportKey_foldsCamelCaseAndSpacing() {
        assertEquals(
            WorkoutEditing.sportKey("TraditionalStrengthTraining"),
            WorkoutEditing.sportKey("Traditional Strength Training"),
        )
        assertEquals(WorkoutEditing.sportKey("Running"), WorkoutEditing.sportKey("running"))
        assertNotEquals(WorkoutEditing.sportKey("Running"), WorkoutEditing.sportKey("Cycling"))
    }

    @Test
    fun sameActivity_requiresSportAndMajorityOverlap() {
        val live = richRow(1000, 4600, "Running", "whoop")              // 60 min
        val importDrift = thinImport(1040, 4570, "Running", "health-connect")
        assertTrue(WorkoutEditing.sameActivity(live, importDrift))       // same sport, near-full overlap
        // Different sport in the same window is NOT the same activity.
        val otherSport = thinImport(1040, 4570, "Cycling", "health-connect")
        assertFalse(WorkoutEditing.sameActivity(live, otherSport))
        // Back-to-back same-sport sessions that only touch at the edge stay distinct (<50% overlap).
        val nextRun = richRow(4500, 8100, "Running", "whoop")
        assertFalse(WorkoutEditing.sameActivity(live, nextRun))
    }

    @Test
    fun dedupCrossSource_collapsesLiveAndImportKeepingRicher() {
        val live = richRow(1000, 4600, "Running", "whoop")
        val hc = thinImport(1030, 4580, "Running", "health-connect")
        // Order shouldn't matter — the richer (live) row always survives.
        val a = WorkoutEditing.dedupCrossSource(listOf(live, hc))
        val b = WorkoutEditing.dedupCrossSource(listOf(hc, live))
        assertEquals(1, a.size)
        assertEquals(1, b.size)
        assertEquals("whoop", a.first().source)
        assertEquals("whoop", b.first().source)
        assertEquals(14.0, a.first().strain!!, 1e-9) // kept the row with the captured trace
    }

    @Test
    fun dedupCrossSourceTrace_keptIsByteIdenticalAndNamesThePair() {
        // The Workouts test-mode dedup twin must return the SAME kept list dedupCrossSource does, plus a
        // decision line naming the kept vs dropped source. Mirrors the Swift dedup-trace parity test.
        val live = richRow(1000, 4600, "Running", "whoop")
        val hc = thinImport(1030, 4580, "Running", "health-connect")
        val plain = WorkoutEditing.dedupCrossSource(listOf(live, hc))
        val (kept, trace) = WorkoutEditing.dedupCrossSourceTrace(listOf(live, hc))
        assertEquals(plain.map { it.source }, kept.map { it.source })
        assertEquals(1, kept.size)
        assertEquals("whoop", kept.first().source)
        assertEquals(1, trace.size)
        assertTrue(trace[0].contains("dedup sport=running"))
        assertTrue(trace[0].contains("kept=strap"))
        assertTrue(trace[0].contains("dropped=apple"))
        assertFalse(trace.any { it.contains("\u2014") })
    }

    @Test
    fun dedupCrossSourceTrace_emitsNothingForDistinctSessions() {
        val run = richRow(1000, 4600, "Running", "whoop")
        val lift = richRow(5000, 8600, "Strength Training", "whoop")
        val (kept, trace) = WorkoutEditing.dedupCrossSourceTrace(listOf(run, lift))
        assertEquals(2, kept.size)
        assertTrue(trace.isEmpty())
    }

    @Test
    fun dedupCrossSource_keepsNonImportOnRichnessTie() {
        // Two equally-thin rows: a strap "manual" live row and a Health Connect import. Keep the strap one.
        val manual = thinImport(1000, 4600, "Walking", "manual")
        val hc = thinImport(1010, 4590, "Walking", "health-connect")
        val out = WorkoutEditing.dedupCrossSource(listOf(hc, manual))
        assertEquals(1, out.size)
        assertEquals("manual", out.first().source)
    }

    @Test
    fun dedupCrossSource_leavesDistinctSessionsAndIsStable() {
        val run = richRow(1000, 4600, "Running", "whoop")
        val lift = richRow(5000, 8600, "Strength Training", "whoop")
        val hcRun = thinImport(1020, 4580, "Running", "health-connect")
        val out = WorkoutEditing.dedupCrossSource(listOf(run, lift, hcRun))
        // The run pair collapses to one; the lift is untouched. Two sessions, original order preserved.
        assertEquals(2, out.size)
        assertEquals("Running", out[0].sport)
        assertEquals("Strength Training", out[1].sport)
    }

    // MARK: - detected-vs-real overlap collapse (#975)

    @Test
    fun detectedShadow_isDroppedWhenItOverlapsAManualSession() {
        val manual = richRow(1000, 4600, "Strength Training", "manual")
        val detected = row("my-whoop-noop", 900, 4800, "detected", "my-whoop-noop",
            avgHr = 175, maxHr = 190, strain = 19.0)   // wider window, implausibly hot
        val out = WorkoutEditing.dedupCrossSource(listOf(detected, manual))
        assertEquals(1, out.size)
        assertEquals("manual", out.first().source)
    }

    @Test
    fun detectedBout_keptWhenItDoesNotOverlapAnyReal() {
        val detected = row("my-whoop-noop", 1000, 4600, "detected", "my-whoop-noop",
            avgHr = 150, maxHr = 170, strain = 12.0)
        val manualLater = richRow(20_000, 23_600, "Running", "manual")
        val out = WorkoutEditing.dedupCrossSource(listOf(detected, manualLater))
        assertEquals(2, out.size)
        assertTrue(out.any { WorkoutEditing.classify(it.source) == WorkoutSource.DETECTED })
    }

    @Test
    fun detectedShadow_notDroppedForBriefTouchingOverlap() {
        val manual = richRow(1000, 4600, "Running", "manual")            // 60 min
        val detected = row("my-whoop-noop", 4500, 8100, "detected", "my-whoop-noop",
            avgHr = 150, strain = 12.0)                                  // 60 min, 100 s overlap
        val out = WorkoutEditing.dedupCrossSource(listOf(manual, detected))
        assertEquals(2, out.size)
    }

    @Test
    fun dedupTrace_emitsDroppedShadowLineAndStaysByteIdentical() {
        val manual = richRow(1000, 4600, "Strength Training", "manual")
        val detected = row("my-whoop-noop", 900, 4800, "detected", "my-whoop-noop",
            avgHr = 175, strain = 19.0)
        val plain = WorkoutEditing.dedupCrossSource(listOf(detected, manual))
        val (kept, trace) = WorkoutEditing.dedupCrossSourceTrace(listOf(detected, manual))
        assertEquals(plain.map { it.source }, kept.map { it.source })
        assertEquals(1, kept.size)
        assertEquals("manual", kept.first().source)
        assertTrue(trace.any { it.contains("detectedBout verdict=droppedShadow") })
        assertTrue(trace.any { it.contains("overlapSource=manual") })
        assertFalse(trace.any { it.contains("—") })
    }

    // MARK: - trace privacy (L5) + dedup label (L8)

    @Test
    fun traceSportKey_whitelistsCatalogAndFoldsFreeTextToCustom() {
        // L5 PRIVACY: a catalogue sport passes through as its key; a user-named free-text sport never reaches
        // the export and folds to "custom"; the detector's "Activity" token stays "activity".
        assertEquals("running", WorkoutEditing.traceSportKey("Running"))
        assertEquals(WorkoutEditing.sportKey("Open-water swim"), WorkoutEditing.traceSportKey("Open-water swim"))
        assertEquals("activity", WorkoutEditing.traceSportKey("detected"))
        // A free-typed name (#519 free text) MUST NOT surface verbatim.
        assertEquals("custom", WorkoutEditing.traceSportKey("Johns Birthday 5k"))
        assertNotEquals(WorkoutEditing.sportKey("Johns Birthday 5k"), WorkoutEditing.traceSportKey("Johns Birthday 5k"))
        // An off-catalogue WHOOP token also folds to custom (privacy-conservative).
        assertEquals("custom", WorkoutEditing.traceSportKey("TraditionalStrengthTraining"))
    }

    @Test
    fun dedupTrace_labelsKeptDroppedOnSameStartSameSourcePair() {
        // L8: two rows sharing startTs AND source but differing in richness. The OLD (startTs, source) tuple
        // check could not tell which won; the label must follow the REAL keep rule (richer kept).
        val rich = richRow(1000, 4600, "Running", "whoop") // richness high
        // Same start AND source as `rich`, but poorer (energy only) - forces the tuple-collision case.
        val thin = WorkoutRow(
            deviceId = "my-whoop", startTs = 1000, endTs = 4600, sport = "Running", source = "whoop",
            durationS = 3600.0, energyKcal = 590.0,
        )
        val (_, trace) = WorkoutEditing.dedupCrossSourceTrace(listOf(thin, rich))
        assertEquals(1, trace.size)
        val keptRich = WorkoutEditing.richness(rich)
        val droppedRich = WorkoutEditing.richness(thin)
        assertTrue(keptRich > droppedRich)
        assertTrue(trace[0], trace[0].contains("kept=strap(richness=$keptRich)"))
        assertTrue(trace[0], trace[0].contains("dropped=strap(richness=$droppedRich)"))
    }

    // MARK: - Filter predicate (#64)

    private fun fullRow(
        start: Long, end: Long, sport: String, source: String,
        avgHr: Int? = null, kcal: Double? = null, dist: Double? = null,
        strain: Double? = null, maxHr: Int? = null, notes: String? = null,
    ) = WorkoutRow(
        deviceId = "my-whoop", startTs = start, endTs = end, sport = sport, source = source,
        durationS = (end - start).toDouble(), energyKcal = kcal, avgHr = avgHr, maxHr = maxHr,
        strain = strain, distanceM = dist, zonesJSON = null, notes = notes, routePolyline = null,
    )

    @Test
    fun filter_inactiveWhenEmptyPassesEverythingUntouched() {
        val rows = listOf(
            fullRow(100, 3700, "Running", "whoop"),
            fullRow(5000, 8600, "Cycling", "manual"),
        )
        val f = WorkoutFilter()
        assertFalse(f.isActive)
        assertEquals(rows, f.apply(rows))
    }

    @Test
    fun filter_sportSourceAndSearchCompose() {
        val run = fullRow(100, 3700, "Running", "whoop")
        val manualRun = fullRow(5000, 8600, "Running", "manual")
        val cycle = fullRow(9000, 12000, "Cycling", "manual")
        val detected = fullRow(13000, 14000, "detected", "my-whoop-noop")
        val rows = listOf(run, manualRun, cycle, detected)

        assertEquals(listOf(run, manualRun), WorkoutFilter(sport = "Running").apply(rows))
        // "detected" folds to "Activity" for the sport facet.
        assertEquals(listOf(detected), WorkoutFilter(sport = "Activity").apply(rows))
        assertEquals(listOf(manualRun, cycle), WorkoutFilter(sourceClass = WorkoutSource.MANUAL).apply(rows))
        assertEquals(
            listOf(manualRun),
            WorkoutFilter(sport = "Running", sourceClass = WorkoutSource.MANUAL).apply(rows),
        )
        assertEquals(listOf(cycle), WorkoutFilter(search = "cyc").apply(rows))
        assertEquals(listOf(run, manualRun), WorkoutFilter(search = "  RUN ").apply(rows))
        assertEquals(
            listOf(run),
            WorkoutFilter(sport = "Running", sourceClass = WorkoutSource.WHOOP, search = "run").apply(rows),
        )
    }

    // MARK: - dedup perf refactor: bucketed collapse == naive walk (byte-identical)

    private fun isWearerLogged(row: WorkoutRow): Boolean =
        row.source.lowercase().let { it == "manual" || it == "detected-confirmed" || it.startsWith("native-training") }

    /** The O(n²) collapse, kept here as the oracle the bucketed version must match. */
    private fun naiveDedupCrossSource(rows: List<WorkoutRow>): List<WorkoutRow> {
        val input = WorkoutEditing.dropDetectedShadows(rows)
        val kept = ArrayList<WorkoutRow>(input.size)
        val logged = HashSet<Int>()
        outer@ for (row in input) {
            val rowLogged = isWearerLogged(row)
            for (i in kept.indices) {
                if (!(i in logged && rowLogged) && WorkoutEditing.sameActivity(kept[i], row)) {
                    kept[i] = WorkoutEditing.preferred(kept[i], row)
                    if (rowLogged) logged += i
                    continue@outer
                }
            }
            if (rowLogged) logged += kept.size
            kept.add(row)
        }
        return kept
    }

    /**
     * The bucketed [WorkoutEditing.dedupCrossSource] must be BYTE-IDENTICAL to the naive walk it replaced —
     * same kept set, same order, same [WorkoutEditing.preferred] winner per collapse — over thousands of
     * randomised inputs. Sport strings include case/space variants that fold to the same sportKey (so the
     * bucket key is exercised) and detected/real mixes (so dropDetectedShadows runs). This is what lets the
     * O(n²)->near-linear change ship without a device: correctness is proven against the old behaviour.
     */
    @Test
    fun dedupCrossSource_bucketedMatchesNaiveOverRandomInputs() {
        val sports = listOf(
            "Running", "running", "Cycling", "yoga", "custom", "Walking",
            "TraditionalStrengthTraining", "Traditional Strength Training", "detected",
        )
        val sources = listOf("apple-health", "whoop", "my-whoop", "manual", "my-whoop-noop", "lifting", "activity-file")
        val rnd = java.util.Random(20260713L)
        repeat(2000) {
            val n = rnd.nextInt(14)
            val rows = ArrayList<WorkoutRow>(n)
            repeat(n) {
                val start = 1_000L + rnd.nextInt(20) * 300L          // clustered starts -> real overlaps
                val dur = 300L + rnd.nextInt(12) * 300L
                rows.add(
                    WorkoutRow(
                        deviceId = "dev",
                        startTs = start,
                        endTs = start + dur,
                        sport = sports[rnd.nextInt(sports.size)],
                        source = sources[rnd.nextInt(sources.size)],
                        durationS = dur.toDouble(),
                        energyKcal = if (rnd.nextBoolean()) rnd.nextInt(800).toDouble() else null,
                        avgHr = if (rnd.nextBoolean()) 90 + rnd.nextInt(80) else null,
                        maxHr = if (rnd.nextBoolean()) 120 + rnd.nextInt(80) else null,
                        strain = if (rnd.nextBoolean()) rnd.nextDouble() * 21.0 else null,
                        distanceM = if (rnd.nextBoolean()) rnd.nextInt(15000).toDouble() else null,
                    ),
                )
            }
            val expected = naiveDedupCrossSource(rows)
            val actual = WorkoutEditing.dedupCrossSource(rows)
            assertEquals("bucketed dedup diverged from naive for input: $rows", expected, actual)
            // The trace twin must return the exact same kept list the plain path does.
            assertEquals(actual, WorkoutEditing.dedupCrossSourceTrace(rows).first)
        }
    }
}
