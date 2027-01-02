package com.noop.data

import com.noop.core.runCatchingCancellable
import com.noop.analytics.Calories
import com.noop.analytics.EffortScore
import com.noop.analytics.StrainScorer
import com.noop.analytics.UserProfile
import com.noop.prefs.ProfileStore
import com.noop.core.CoreRead
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Seeds a comprehensive, self-contained demo dataset so the **dev** build is a full
 * walkthrough of every screen — Today, Sleep, Trends, Workouts, Health, Stress,
 * Insights, Explore, Compare, Apple Health — with no strap and no import required.
 *
 * The caller gates this to `BuildConfig.ENABLE_DEMO`, so the full app never seeds and
 * starts clean. It is a no-op if "my-whoop" already holds daily rows, so it runs at most
 * once and never clobbers real data.
 *
 * Everything here is **synthetic and deterministic** (fixed RNG seed). Nothing is real
 * biometric data. Values are physiologically plausible and internally correlated
 * (recovery ↔ HRV ↔ resting-HR ↔ sleep; strain ↔ workouts; a slow fitness drift over
 * the window) so the charts, trends and insights all read like a real account.
 */
object DemoSeeder {

    internal const val WHOOP = "my-whoop"
    // Heart rate is stored under the canonical WHOOP id: the core reads only registered straps and that id, so a separate demo id was invisible to Strain, zones and calories.
    internal const val DEMO_HR_DEVICE = WHOOP
    private const val APPLE = "apple-health"
    /** The demo person's own maximum heart rate. */
    private const val DEMO_HR_MAX = 186.0
    // The NOOP-COMPUTED strap source ("<strap>-noop") the IntelligenceEngine persists its derived weekly
    // scores under (fitness_age / vo2max_est / vitality / body_age). The Health screen + Today "Your cards"
    // + Trends resolve these through the computed UNION (WhoopRepository.metricSeriesComputedUnion), which in
    // the demo (activeStrapId "my-whoop") reads "my-whoop-noop" — so the demo MUST seed them here, not under
    // the imported "my-whoop" source, or those surfaces read empty ("No Data") while the rest of the demo is
    // full. Mirrors the real engine's write target.
    private const val WHOOP_NOOP = "$WHOOP-noop"
    private const val DAYS = 120


    private val SPORTS = listOf(
        "Running", "Cycling", "Strength", "HIIT", "Swimming", "Yoga", "Walking", "Rowing"
    )

    private val seedMutex = Mutex()

    /** Seed only if the demo (and the user) has no daily history yet. Safe to call on every launch. */
    suspend fun seedIfEmpty(repo: WhoopRepository) {
        seedMutex.withLock {
            val existing = repo.days(WHOOP).size
            runCatchingCancellable { android.util.Log.i("DemoSeeder", "seedIfEmpty: $WHOOP holds $existing daily rows") }
            if (existing > 0) return
            seed(repo)
        }
    }

    /**
     * Demo-only: seed a SECOND paired device (a Polar H10) into the registry so the Devices screen shows
     * the WHOOP (Active) alongside a paired generic strap out of the box — no real hardware needed. The
     * WHOOP `pairedDevice` row itself is created by the v7→v8 migration; this only adds the demo strap, and
     * only if the registry currently holds exactly the WHOOP (so it runs at most once and never clobbers a
     * real pairing). Gated by the caller to `BuildConfig.ENABLE_DEMO`. Status `paired` (not active), so the
     * SourceCoordinator stays dormant on the WHOOP and the existing live flow is untouched.
     */
    suspend fun seedDemoDeviceIfNeeded(registry: DeviceRegistry) {
        val devices = registry.all()
        // Only seed when the registry is the freshly-migrated single-WHOOP state.
        if (devices.size != 1) return
        if (!SourceCoordinatorIsWhoop(devices.first())) return
        val now = System.currentTimeMillis() / 1000
        registry.add(
            PairedDeviceRow(
                id = "demo-polar-h10",
                brand = "Polar",
                model = "H10",
                nickname = null,
                sourceKind = SourceKind.liveBLE.name,
                capabilities = "hr,hrv",
                status = DeviceStatus.paired.name,
                addedAt = now,
                // A plausible "Last seen 3h ago" so the card's last-seen line reads naturally in the demo.
                lastSeenAt = now - 3 * 3600,
            ),
        )
    }

    /** Local WHOOP check, kept here so DemoSeeder (data layer) needn't import the BLE-layer coordinator. */
    private fun SourceCoordinatorIsWhoop(d: PairedDeviceRow): Boolean =
        d.id == "my-whoop" || d.brand.equals("WHOOP", ignoreCase = true)

    private suspend fun seed(repo: WhoopRepository) {
        val rng = Random(0xC0FFEE)
        val zone = ZoneId.systemDefault()
        // The one anchor instant: everything below is either a fixed clock time on its date or dropped when it has not
        // happened by now. Nothing is moved, so a reseed at another minute gives the same times.
        val nowSec = java.time.Instant.now().epochSecond
        val startDay = LocalDate.now().minusDays((DAYS - 1).toLong())

        repo.upsertDevice(WHOOP, name = "WHOOP (demo)")

        val daily = ArrayList<DailyMetric>(DAYS)
        val sleeps = ArrayList<SleepSession>(DAYS)
        val series = ArrayList<MetricSeriesRow>(DAYS * 2)
        val apple = ArrayList<AppleDaily>(DAYS)
        val workouts = ArrayList<WorkoutRow>()
        val journal = ArrayList<JournalEntry>()
        // Every night (finished or still going) drives the heart-rate trace; only finished nights are stored.
        val nights = ArrayList<SleepSession>(DAYS)
        // Days whose night has not ended yet: no daily row, no sleep figures.
        val unsettledDays = HashSet<String>()

        var weight = 79.5
        var fitness = 0.0 // slow upward drift: HRV rises, resting-HR falls, VO2max climbs

        for (i in 0 until DAYS) {
            val date = startDay.plusDays(i.toLong())
            val day = date.toString() // ISO yyyy-MM-dd
            val weekend = date.dayOfWeek.value >= 6
            fitness += 0.012

            // --- training load for the day ---
            val trains = if (weekend) rng.nextDouble() < 0.40 else rng.nextDouble() < 0.62
            val nWorkouts = if (!trains) 0 else if (rng.nextDouble() < 0.22) 2 else 1

            // --- sleep architecture ---
            val totalSleep = gauss(rng, 430.0, 35.0).coerceIn(300.0, 540.0)
            val efficiency = gauss(rng, 89.0, 4.0).coerceIn(72.0, 98.0)
            val deep = (totalSleep * gauss(rng, 0.20, 0.03)).coerceIn(35.0, 130.0)
            val rem = (totalSleep * gauss(rng, 0.23, 0.03)).coerceIn(45.0, 150.0)
            val light = (totalSleep - deep - rem).coerceAtLeast(60.0)
            val disturbances = gauss(rng, 6.0, 3.0).coerceIn(0.0, 18.0).toInt()

            // --- autonomic markers ---
            val hrv = (gauss(rng, 78.0 + fitness * 1.5, 12.0) + (if (weekend) 6 else 0) - nWorkouts * 4)
                .coerceIn(28.0, 150.0)
            val rhr = (gauss(rng, 56.0 - fitness * 0.4, 3.0) + nWorkouts * 1.2)
                .coerceIn(42.0, 70.0).toInt()
            val spo2 = gauss(rng, 96.5, 0.8).coerceIn(93.0, 100.0)
            val skinTempDev = gauss(rng, 0.0, 0.25).coerceIn(-1.2, 1.4)
            val resp = gauss(rng, 14.6, 0.9).coerceIn(11.0, 19.0)

            // --- recovery: a function of HRV, sleep quality and resting-HR ---
            val recovery = (
                40 + (hrv - 70) * 0.55 + (efficiency - 85) * 0.6 + (totalSleep - 420) * 0.03 -
                    (rhr - 55) * 1.4 - disturbances * 0.8 + gauss(rng, 0.0, 5.0)
                ).coerceIn(8.0, 99.0)

            // Day strain is scored from the seeded heart rate after it is built (see below), never drawn.

            // --- sleep session: previous night ~23:10 → wake (exact arithmetic: endTs - startTs == asleep + awake) ---
            val plannedOnset = date.minusDays(1).atTime(23, 10).atZone(zone).toEpochSecond() + rng.nextInt(-1800, 1800)
            val deepR = round1(deep)
            val remR = round1(rem)
            val lightR = round1(light)
            val asleepR = round1(deepR + remR + lightR)
            val awakeR = round1(((asleepR / (efficiency / 100.0)) - asleepR).coerceAtLeast(4.0))
            val inBedSec = ((asleepR + awakeR) * 60.0).roundToLong()
            // A night ends by 08:15 at the latest (kept length, earlier start), so the 08:30 caffeine is never inside it.
            val onset = minOf(plannedOnset, date.atTime(8, 15).atZone(zone).toEpochSecond() - inBedSec)
            val effExact = round1((asleepR / (asleepR + awakeR)) * 100.0)
            val night = SleepSession(
                deviceId = WHOOP, startTs = onset, endTs = onset + inBedSec,
                efficiency = effExact, restingHr = rhr, avgHrv = round1(hrv),
                stagesJSON = stagesJson(onset, inBedSec, deepR, remR, lightR, awakeR),
            )
            nights.add(night)
            val nightOver = night.endTs <= nowSec
            if (nightOver) sleeps.add(night) else unsettledDays.add(day)

            // --- long-format extras (body composition) under my-whoop ---
            weight += gauss(rng, -0.02, 0.18)
            series.add(MetricSeriesRow(WHOOP, day, "weightKg", round2(weight)))
            series.add(
                MetricSeriesRow(
                    WHOOP, day, "bodyFatPct",
                    round1((18.0 - fitness * 0.2 + gauss(rng, 0.0, 0.4)).coerceIn(10.0, 24.0))
                )
            )
            // Export-verbatim sleep figures (same metricSeries keys the importers write), so
            // the demo Sleep tiles exercise the prefer-imported path.
            val demoNeedMin = (totalSleep + gauss(rng, 25.0, 20.0)).coerceIn(420.0, 560.0)
            series.add(MetricSeriesRow(WHOOP, day, "sleep_performance",
                round1((totalSleep / demoNeedMin * 100.0).coerceAtMost(100.0))))
            series.add(MetricSeriesRow(WHOOP, day, "sleep_consistency",
                round1(gauss(rng, 80.0, 8.0).coerceIn(40.0, 100.0))))
            series.add(MetricSeriesRow(WHOOP, day, "sleep_need_min", round1(demoNeedMin)))
            series.add(MetricSeriesRow(WHOOP, day, "sleep_debt_min",
                round1((demoNeedMin - totalSleep).coerceAtLeast(0.0))))

            // --- Apple Health daily aggregate ---
            val steps = gauss(rng, 8500.0, 2600.0).coerceIn(1200.0, 19000.0).toInt()
            apple.add(
                AppleDaily(
                    deviceId = APPLE, day = day,
                    steps = steps,
                    activeKcal = null, // from the steps and the sessions' heart rate below
                    basalKcal = round1(gauss(rng, 1650.0, 40.0)),
                    vo2max = round1((46 + fitness * 0.3 + gauss(rng, 0.0, 0.5)).coerceIn(38.0, 56.0)),
                    avgHr = gauss(rng, 72.0, 5.0).toInt(),
                    maxHr = gauss(rng, 150.0, 12.0).toInt(),
                    walkingHr = gauss(rng, 108.0, 6.0).toInt(),
                    weightKg = round2(weight),
                )
            )

            // --- workouts on training days ---
            repeat(nWorkouts) { k ->
                val sport = SPORTS[rng.nextInt(SPORTS.size)]
                val durSec = (gauss(rng, 48.0, 16.0).coerceIn(18.0, 110.0) * 60)
                val start = date.atTime(if (weekend) 9 else 18, rng.nextInt(0, 50))
                    .atZone(zone).toEpochSecond() + k * 3600
                val src = if (rng.nextDouble() < 0.7) WHOOP else APPLE
                val distanceSports = setOf("Running", "Cycling", "Walking", "Swimming", "Rowing")
                val distance = if (sport in distanceSports) round1(gauss(rng, 6500.0, 2500.0).coerceAtLeast(500.0)) else null
                // A session that has not finished by now is dropped, and one that would run into the night is too (draws above are kept, so a reseed does not shift later values).
                if (!hasHappened(start, durSec.toLong(), nowSec) || start < night.endTs) return@repeat
                workouts.add(
                    WorkoutRow(
                        deviceId = src, startTs = start, endTs = start + durSec.toLong(),
                        sport = sport, source = src,
                        durationS = round1(durSec),
                        // avg/max/kcal stay null: the app derives them from the seeded heart rate, so they cannot disagree with it.
                        energyKcal = null, avgHr = null, maxHr = null,
                        // Scored from the seeded heart rate below, so it cannot disagree with it.
                        strain = null,
                        distanceM = distance,
                        // No stored zones: the Workouts screen derives them from the seeded heart rate, so they cannot disagree with it.
                        zonesJSON = null,
                        notes = null,
                    )
                )
            }

            daily.add(
                DailyMetric(
                    deviceId = WHOOP, day = day,
                    totalSleepMin = round1(totalSleep), efficiency = round1(efficiency),
                    deepMin = round1(deep), remMin = round1(rem), lightMin = round1(light),
                    disturbances = disturbances, restingHr = rhr, avgHrv = round1(hrv),
                    recovery = round1(recovery), strain = null, // scored from the seeded heart rate below
                    exerciseCount = workouts.count { it.startTs in date.atStartOfDay(zone).toEpochSecond() until date.plusDays(1).atStartOfDay(zone).toEpochSecond() },
                    spo2Pct = round1(spo2), skinTempDevC = round2(skinTempDev), respRateBpm = round1(resp),
                )
            )

            // --- journal answers for the recent 40 days ---
            if (i >= DAYS - 40) {
                val answers = listOf(
                    "Any alcohol?" to (rng.nextDouble() < 0.18),
                    "Caffeine after 4pm?" to (rng.nextDouble() < 0.30),
                    "Felt stressed?" to (rng.nextDouble() < 0.28),
                )
                // Today's answers do not exist before its night has ended.
                if (nightOver) answers.forEach { (q, a) -> journal.add(JournalEntry(WHOOP, day, q, a)) }
            }
        }

        // --- weekly Fitness Age + VO2max estimate (the engine stamps these on each week's
        // Saturday; mirror that here so the Fitness Age screen renders in the demo build).
        // Trends from ~42 → ~36 (younger) as the demo "fitness" drift climbs; vo2max ~44 → ~50.
        var fitnessAge = 42.0
        var vo2 = 44.0
        var vitality = 55.0      // weekly Vitality (0–100) trending up as the demo habits improve
        var bodyAgeDemo = 40.0   // Body Age (years) trending down (younger)
        for (i in 0 until DAYS) {
            val date = startDay.plusDays(i.toLong())
            if (date.dayOfWeek.value != 6) continue // 6 = Saturday
            val day = date.toString()
            // Seed under the NOOP-COMPUTED source (WHOOP_NOOP), exactly where the IntelligenceEngine writes
            // these derived weekly scores in the real app — so the Health screen, the Today "Your cards"
            // Fitness age / Vitality cards and Trends (all via the computed union) resolve them in the demo instead
            // of showing "No Data". Trends ~42 → ~34 (younger) for Fitness age; vitality climbs ~55 → ~80.
            series.add(MetricSeriesRow(WHOOP_NOOP, day, "fitness_age",
                round1((fitnessAge + gauss(rng, 0.0, 0.3)).coerceIn(34.0, 44.0))))
            series.add(MetricSeriesRow(WHOOP_NOOP, day, "vo2max_est",
                round1((vo2 + gauss(rng, 0.0, 0.4)).coerceIn(42.0, 52.0))))
            series.add(MetricSeriesRow(WHOOP_NOOP, day, "vitality",
                round1((vitality + gauss(rng, 0.0, 1.0)).coerceIn(40.0, 80.0))))
            series.add(MetricSeriesRow(WHOOP_NOOP, day, "body_age",
                round1((bodyAgeDemo + gauss(rng, 0.0, 0.3)).coerceIn(30.0, 45.0))))
            fitnessAge -= 0.75 // ~6 yr younger across the 8 seeded Saturdays
            vo2 += 0.75
            vitality += 2.0
            bodyAgeDemo -= 0.6
        }

        // --- daily "stress" series (0–3) under my-whoop, EXACTLY as a real WHOOP import derives it
        // (WhoopImporter): z = 0.6·((rhr−rmean)/rsd) − 0.6·((hrv−hmean)/hsd), stress = clamp(1.5 + z, 0, 3).
        // Without this the demo had no "stress" series at all, so the Today "Your cards" Stress card,
        // the Stress screen's stored-series path and Trends all read empty. Seeding it makes the demo
        // match an imported export and fixes Stress everywhere in one place.
        run {
            val rhrAll = daily.mapNotNull { it.restingHr?.toDouble() }
            val hrvAll = daily.mapNotNull { it.avgHrv }
            val (rMean, rSd) = meanStd(rhrAll)
            val (hMean, hSd) = meanStd(hrvAll)
            for (d in daily) {
                if (d.day in unsettledDays) continue
                val rhr = d.restingHr?.toDouble() ?: continue
                val hrv = d.avgHrv ?: continue
                val z = 0.6 * ((rhr - rMean) / rSd) - 0.6 * ((hrv - hMean) / hSd)
                series.add(MetricSeriesRow(WHOOP, d.day, "stress", round2((1.5 + z).coerceIn(0.0, 3.0))))
            }
        }

        // The seeded heart rate is the one trace: every session's strain is scored from it, not drawn.
        val recentHr = buildDemoHeartRateSamples(
            deviceId = DEMO_HR_DEVICE,
            days = daily,
            sleeps = nights + demoNap(startDay.plusDays((DAYS - 2).toLong()), zone),
            workouts = workouts,
            zone = zone,
            untilEpochSec = nowSec,
        )
        val restingByDay = daily.associate { it.day to (it.restingHr?.toDouble() ?: 54.0) }
        // Every finished number below is the app's own function run on the seeded heart rate (same calls and options
        // the app uses at save time and for a day), with the demo person's own HRmax.
        val hrMax = DEMO_HR_MAX
        fun dayOf(ts: Long) = java.time.Instant.ofEpochSecond(ts).atZone(zone).toLocalDate().toString()
        val hrByDay = recentHr.groupBy { dayOf(it.ts) }
        val scoredWorkouts = workouts.map { w ->
            val inWindow = recentHr.filter { it.ts in w.startTs..w.endTs }
            val effort = StrainScorer.strain(
                inWindow, maxHR = hrMax, restingHR = restingByDay[dayOf(w.startTs)] ?: 54.0,
                lowIntensity = EffortScore.LowIntensity.Counted,
            )
            w.copy(strain = effort?.let(::round1))
        }
        val scoredDaily = daily.map { d ->
            val samples = hrByDay[d.day].orEmpty()
            // As the core's dayEffort scores a day: a workout's minutes count inside the day, so the day never
            // reads below a workout in it.
            val spans = workouts.filter { dayOf(it.startTs) == d.day }.map { it.startTs until it.endTs }
            d.copy(strain = StrainScorer.strain(
                samples, maxHR = hrMax, restingHR = d.restingHr?.toDouble() ?: 54.0, day = d.day,
                lowIntensity = EffortScore.LowIntensity.CountedIn(spans),
            )?.let(::round1))
        }
        val todayKey = LocalDate.now().toString()
        val profile = UserProfile()
        val scoredApple = apple.map { a ->
            val samples = hrByDay[a.day].orEmpty()
            val sessionKcal = scoredWorkouts.filter { dayOf(it.startTs) == a.day }.sumOf { w ->
                Calories.estimateBoutCalories(recentHr.filter { it.ts in w.startTs..w.endTs }, profile, hrMax, restingByDay[a.day]).first
            }
            // Today has had only the waking hours since 07:00 so far; earlier days are whole.
            val dayStart = LocalDate.parse(a.day).atStartOfDay(zone).toEpochSecond()
            val share = if (a.day == todayKey) ((nowSec - dayStart - 7 * 3600L) / (16 * 3600.0)).coerceIn(0.0, 1.0) else 1.0
            val steps = ((a.steps ?: 0) * share).toInt()
            a.copy(
                steps = steps,
                activeKcal = round1((steps * 0.045 + sessionKcal).coerceIn(0.0, 1400.0)),
                avgHr = samples.takeIf { it.isNotEmpty() }?.let { it.sumOf { s -> s.bpm } / it.size },
                maxHr = samples.maxOfOrNull { it.bpm },
            )
        }

        repo.upsertDailyMetrics(scoredDaily.filter { it.day !in unsettledDays })
        repo.upsertSleepSessions(sleeps)
        repo.upsertMetricSeries(series.filterNot { it.day in unsettledDays && it.key.startsWith("sleep_") })
        repo.upsertAppleDaily(scoredApple)
        if (scoredWorkouts.isNotEmpty()) repo.upsertWorkouts(scoredWorkouts)
        if (journal.isNotEmpty()) repo.upsertJournal(journal)
        // The core no longer seeds a heart-rate trace of its own for the demo, so nothing needs clearing first.
        if (recentHr.isNotEmpty()) repo.insertHr(recentHr, clock = WriteClock.IMPORTED)
    }

    /** The afternoon rest the core's demo marks with still gravity as a detected nap, yesterday 14:00–14:35: the only writer of its heart rate is this seeder. */
    private fun demoNap(yesterday: LocalDate, zone: ZoneId): SleepSession {
        val start = yesterday.atTime(14, 0).atZone(zone).toEpochSecond()
        return SleepSession(deviceId = WHOOP, startTs = start, endTs = start + 35 * 60L)
    }

    /**
     * Builds a pure, deterministic demo 24h HR trace aligned to the EXACT rendered [night] (`SLEEP`)
     * and [workouts] (`ACTIVITY`) windows on [date] in [zone]. Never used on non-demo builds or real
     * physical straps.
     */
    internal fun buildAlignedDemoHeartRateForDay(
        date: LocalDate,
        zone: ZoneId,
        rhr: Int?,
        night: CoreRead.Night?,
        workouts: List<WorkoutRow>,
        upToEpochSec: Long? = null,
        stepSeconds: Long = 300L,
    ): List<CoreRead.HeartPoint> {
        val dayStart = date.atStartOfDay(zone).toEpochSecond()
        val dayEnd = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
        val step = stepSeconds.coerceAtLeast(60L)
        val workoutCoverEnd = workouts.maxOfOrNull { it.endTs }?.let { it + step }
        val effectiveEnd = if (date == LocalDate.now(zone) && upToEpochSec != null) {
            maxOf(upToEpochSec, workoutCoverEnd ?: upToEpochSec).coerceIn(dayStart, dayEnd)
        } else {
            dayEnd
        }
        val sleepRanges = if (night != null && night.endTs > night.startTs) {
            listOf(night.startTs to night.endTs)
        } else {
            emptyList()
        }
        val rhrVal = (rhr ?: 53).toDouble()
        val out = ArrayList<CoreRead.HeartPoint>(((effectiveEnd - dayStart) / step).toInt().coerceAtLeast(0) + 1)
        var ts = dayStart
        while (ts <= effectiveEnd && ts < dayEnd) {
            val bpm = computeAlignedDemoBpm(
                ts = ts,
                dayStart = dayStart,
                rhr = rhrVal,
                sleepRanges = sleepRanges,
                workouts = workouts,
            )
            out.add(CoreRead.HeartPoint(ts = ts, bpm = bpm.roundToInt().toDouble()))
            ts += step
        }
        return out
    }

    /**
     * Generates physiologically coherent synthetic HR samples aligned to local wall-clock sleep and
     * workout windows (`SLEEP` calm near RHR, daytime ~68–84 bpm, `ACTIVITY` peaked squarely inside
     * each seeded workout window matching `avgHr`/`maxHr`) across any [ZoneId].
     */
    internal fun buildDemoHeartRateSamples(
        deviceId: String,
        days: List<DailyMetric>,
        sleeps: List<SleepSession>,
        workouts: List<WorkoutRow>,
        zone: ZoneId,
        stepSeconds: Long = 120L,
        untilEpochSec: Long = Long.MAX_VALUE,
    ): List<HrSample> {
        if (days.isEmpty()) return emptyList()
        val out = ArrayList<HrSample>(days.size * (86_400 / stepSeconds.toInt()))
        val step = stepSeconds.coerceAtLeast(60L)
        for (d in days) {
            val date = runCatching { LocalDate.parse(d.day) }.getOrNull() ?: continue
            val dayStart = date.atStartOfDay(zone).toEpochSecond()
            val dayEnd = date.plusDays(1).atStartOfDay(zone).toEpochSecond()
            val rhr = (d.restingHr ?: 54).toDouble()
            val daySleeps = sleeps
                .filter { it.endTs >= dayStart && it.startTs <= dayEnd }
                .map { it.startTs to it.endTs }
            val dayWorkouts = workouts.filter { it.endTs >= dayStart && it.startTs <= dayEnd }
            // The regular grid, plus a minute grid inside each workout so the warm-up and cool-down show.
            val stamps = sortedSetOf<Long>()
            var g = dayStart
            while (g < dayEnd) { stamps.add(g); g += step }
            for (w in dayWorkouts) {
                var t = maxOf(w.startTs, dayStart)
                while (t <= minOf(w.endTs, dayEnd - 1)) { stamps.add(t); t += 60L }
            }
            for (ts in stamps.filter { it <= untilEpochSec }) {
                val bpm = computeAlignedDemoBpm(
                    ts = ts,
                    dayStart = dayStart,
                    rhr = rhr,
                    sleepRanges = daySleeps,
                    workouts = dayWorkouts,
                )
                out.add(HrSample(deviceId = deviceId, ts = ts, bpm = bpm.roundToInt()))
            }
        }
        return out
    }

    /** A session counts only once it has finished (less a small guard); one that has not is dropped, never moved. */
    internal fun hasHappened(startSec: Long, durationSec: Long, nowSec: Long, guardSec: Long = 300L): Boolean =
        startSec + durationSec <= nowSec - guardSec

    /** How one sport's heart rate moves: level, ceiling, warm-up/cool-down share of the session, a slow drift across the middle, and a repeating swing. */
    internal data class SportShape(
        val avg: Double, val peak: Double, val warm: Double, val cool: Double,
        val drift: Double, val swingBpm: Double, val swingPeriodSec: Double,
    )

    internal fun demoSportShape(sport: String): SportShape = when (sport) {
        "Running" -> SportShape(158.0, 178.0, 0.10, 0.06, 14.0, 3.0, 120.0)   // steady, creeping up
        "Cycling" -> SportShape(148.0, 170.0, 0.12, 0.08, 8.0, 7.0, 400.0)    // rolling
        "HIIT" -> SportShape(160.0, 182.0, 0.12, 0.06, 4.0, 14.0, 240.0)      // hard/easy rounds
        "Rowing" -> SportShape(150.0, 172.0, 0.10, 0.06, 6.0, 5.0, 150.0)
        "Swimming" -> SportShape(140.0, 162.0, 0.15, 0.08, 4.0, 8.0, 300.0)
        "Strength" -> SportShape(118.0, 142.0, 0.15, 0.08, 0.0, 12.0, 180.0)  // sets
        "Walking" -> SportShape(104.0, 118.0, 0.06, 0.04, 2.0, 3.0, 300.0)
        else -> SportShape(92.0, 104.0, 0.12, 0.10, 0.0, 2.0, 360.0)          // yoga: low and flat
    }

    private fun computeAlignedDemoBpm(
        ts: Long,
        dayStart: Long,
        rhr: Double,
        sleepRanges: List<Pair<Long, Long>>,
        workouts: List<WorkoutRow>,
    ): Double {
        val tMin = (ts - dayStart) / 60.0
        val workout = workouts.firstOrNull { ts in it.startTs..it.endTs }
        val sleep = sleepRanges.firstOrNull { ts in it.first..it.second }
        return when {
            workout != null -> {
                val dur = (workout.endTs - workout.startTs).coerceAtLeast(60L).toDouble()
                val shape = demoSportShape(workout.sport)
                val avg = workout.avgHr?.toDouble() ?: shape.avg
                val peak = maxOf(workout.maxHr?.toDouble() ?: shape.peak, avg + 8.0)
                val ambient = (rhr + 12.0).coerceIn(62.0, 72.0)
                val t = (ts - workout.startTs).toDouble()
                // Warm-up and cool-down follow the session's length: a share of it, never under 2 min or over 10.
                val warmSec = (dur * shape.warm).coerceIn(120.0, 600.0)
                val coolSec = (dur * shape.cool).coerceIn(120.0, 600.0)
                val level = avg - 4.0
                when {
                    t < warmSec -> ambient + (t / warmSec) * (level - ambient)
                    t > dur - coolSec -> ambient + ((dur - t) / coolSec) * (level - ambient)
                    else -> {
                        val p = ((t - warmSec) / (dur - warmSec - coolSec).coerceAtLeast(1.0)).coerceIn(0.0, 1.0)
                        (level + shape.drift * (p - 0.5) + shape.swingBpm * sin(t / shape.swingPeriodSec * 2.0 * PI))
                            .coerceIn(avg - 18.0, peak)
                    }
                }
            }
            sleep != null -> {
                val dur = (sleep.second - sleep.first).coerceAtLeast(60L).toDouble()
                val u = ((ts - sleep.first) / dur).coerceIn(0.0, 1.0)
                // Calm nocturnal dip (a little under the day's resting heart rate) transitioning cleanly to daytime right at sleep.endTs
                val dip = -2.0 * sin(u * PI) + 1.5 * sin(tMin / 28.0)
                (rhr - 0.5 + dip).coerceAtLeast(42.0)
            }
            else -> {
                // Realistic daytime ambient HR (~64–76 bpm), plus a 22-minute morning brisk-walk
                // pulse (08:22–08:44, strictly after the 08:15 latest wake guard) when no completed
                // workout exists yet so daytime steps register non-zero Day Strain (~3.5–4.5) instead of 0.0.
                val daytimeBase = (rhr + 12.0).coerceIn(62.0, 70.0)
                val ambient = (daytimeBase + 3.0 * sin(tMin / 75.0) + 2.0 * cos(tMin / 23.0)).coerceIn(58.0, 76.0)
                if (workouts.isEmpty() && tMin in 502.0..524.0) {
                    val u = ((tMin - 502.0) / 22.0).coerceIn(0.0, 1.0)
                    val targetPeak = (rhr + 0.62 * (190.0 - rhr)).coerceIn(134.0, 144.0)
                    ambient + sin(u * PI) * (targetPeak - ambient)
                } else {
                    ambient
                }
            }
        }
    }

    // MARK: - helpers

    /** Box–Muller normal sample. */
    private fun gauss(rng: Random, mean: Double, sd: Double): Double {
        val u1 = rng.nextDouble().coerceIn(1e-9, 1.0)
        val u2 = rng.nextDouble()
        return mean + sd * (sqrt(-2.0 * ln(u1)) * cos(2.0 * PI * u2))
    }

    private fun round1(x: Double) = round(x * 10.0) / 10.0
    private fun round2(x: Double) = round(x * 100.0) / 100.0

    /** Mean + (population) standard deviation of a sample; SD floored so a z-score never divides by zero.
     *  Mirrors WhoopImporter.meanStd, used to derive the demo "stress" series exactly like a real import. */
    private fun meanStd(a: List<Double>): Pair<Double, Double> {
        if (a.isEmpty()) return 0.0 to 1.0
        val m = a.sum() / a.size
        val v = a.sumOf { (it - m) * (it - m) } / a.size
        return m to maxOf(sqrt(v), 0.0001)
    }

    /** A plausible night as timed stage segments ({start,end,stage}, epoch seconds) that fill [onset, onset+inBedSec) and add up to the given minutes. */
    private fun stagesJson(onset: Long, inBedSec: Long, deep: Double, rem: Double, light: Double, awakeMin: Double): String {
        val plan = listOf(
            "wake" to awakeMin * 0.3, "light" to light * 0.35, "deep" to deep * 0.6, "light" to light * 0.30,
            "rem" to rem * 0.6, "wake" to awakeMin * 0.4, "deep" to deep * 0.4, "light" to light * 0.35,
            "rem" to rem * 0.4, "wake" to awakeMin * 0.3,
        )
        val arr = JSONArray()
        var t = onset
        plan.forEachIndexed { i, (stage, min) ->
            val end = if (i == plan.lastIndex) onset + inBedSec else minOf(onset + inBedSec, t + (min * 60.0).roundToLong())
            if (end > t) arr.put(JSONObject().put("start", t).put("end", end).put("stage", stage))
            t = end
        }
        return arr.toString()
    }
}
