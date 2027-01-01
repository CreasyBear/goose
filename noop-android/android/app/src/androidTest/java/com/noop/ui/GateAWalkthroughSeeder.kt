package com.noop.ui

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.noop.biohack.BiohackStoreHandle
import com.noop.biohack.BiohackStoreMode
import com.noop.biohack.CoreBiohackStore
import com.noop.biohack.DoseEvent
import com.noop.biohack.PatientSeeder
import com.noop.biohack.pk.DoseQuantity
import com.noop.biohack.pk.DoseUnit
import com.noop.biohack.pk.Formulation
import com.noop.biohack.pk.KineticModel
import com.noop.biohack.pk.PkCompoundCategory
import com.noop.biohack.pk.PkCompoundSpec
import com.noop.biohack.pk.PkProvenance
import com.noop.biohack.pk.PkProvenanceTier
import com.noop.biohack.pk.Route
import com.noop.biohack.pk.UnitFamily
import com.noop.core.CoreBiohack
import com.noop.core.CoreGooseWire
import com.noop.data.DailyMetric
import com.noop.data.HrSample
import com.noop.data.JournalEntry
import com.noop.data.MetricSeriesRow
import com.noop.data.SleepSession
import com.noop.data.WhoopRepository
import com.noop.data.WorkoutRow
import com.noop.data.WriteClock
import com.noop.prefs.NoopPrefs
import com.noop.ui.device.Terms
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.round
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Pure store seeder for Gate A Step 3 real-root `MainActivity` walkthrough across 4 genuinely
 * distinct synthetic users (NO shared `DemoSeeder` across A, B, and W!):
 * - A (Dense, Australia/Perth): 30 nights (high HRV ~84ms, RHR ~53, ~7h35m sleep, Running + Strength),
 *   multi-compound doses (`BPC-157`, `Semaglutide SC`, `Caffeine`) + active reconstituted vial.
 * - B (Alternate Denver, America/Denver): 30 nights (distinct lower HRV ~52ms, RHR ~64, ~6h22m sleep,
 *   Cycling workouts ONLY), disjoint compounds (`Liraglutide SC`, `Mg L-Threonate`), 0 vials.
 * - C (Empty Day-1, Pacific/Auckland): 0 nights, 0 workouts, 0 HR samples, 0 doses, unpaired strap.
 * - W (WHOOP-Only, UTC): 30 nights (athlete HRV ~96ms, RHR ~48, ~8h15m sleep, Swimming + Rowing),
 *   0 doses, 0 vials, 0 labs.
 *
 * ZERO screen bodies or test shells live here; the shell walkthrough script boots the REAL `MainActivity`.
 */
@RunWith(AndroidJUnit4::class)
class GateAWalkthroughSeeder {

    private companion object {
        const val WHOOP = "my-whoop"
        const val WHOOP_NOOP = "my-whoop-noop"
    }

    private fun markOnboarded(context: Context) {
        val prefs = NoopPrefs.of(context)
        NoopPrefs.commitConsent(prefs, Terms.CURRENT_VERSION, Instant.now())
        NoopPrefs.commitOnboardingCompleted(prefs, AppChangelog.CURRENT_VERSION)
    }

    private fun round1(v: Double): Double = round(v * 10.0) / 10.0
    private fun round2(v: Double): Double = round(v * 100.0) / 100.0

    private fun stagesJson(onset: Long, inBedSec: Long, deep: Double, rem: Double, light: Double, awakeMin: Double): String {
        val plan = listOf(
            "wake" to awakeMin * 0.3, "light" to light * 0.35, "deep" to deep * 0.6, "light" to light * 0.30,
            "rem" to rem * 0.6, "wake" to awakeMin * 0.4, "deep" to deep * 0.4, "light" to light * 0.35,
            "rem" to rem * 0.4, "wake" to awakeMin * 0.3,
        )
        val arr = JSONArray()
        var t = onset
        plan.forEachIndexed { idx, (stage, min) ->
            val end = if (idx == plan.lastIndex) onset + inBedSec else minOf(onset + inBedSec, t + (min * 60.0).roundToLong())
            if (end > t) arr.put(JSONObject().put("start", t).put("end", end).put("stage", stage))
            t = end
        }
        return arr.toString()
    }

    private suspend fun seedWearableProfile(
        repo: WhoopRepository,
        deviceLabel: String,
        zone: ZoneId,
        daysCount: Int,
        rngSeed: Long,
        baseSleepMin: Double,
        baseHrv: Double,
        baseRhr: Int,
        baseRecovery: Double,
        baseStrain: Double,
        sports: List<String>,
        baseFitnessAge: Double,
        baseVo2: Double,
        baseVitality: Double,
        journalQuestions: List<String>,
    ) {
        val rng = Random(rngSeed)
        val today = LocalDate.now(zone)
        val nowSec = Instant.now().epochSecond
        repo.upsertDevice(WHOOP, name = deviceLabel)

        val daily = ArrayList<DailyMetric>(daysCount)
        val sleeps = ArrayList<SleepSession>(daysCount)
        val workouts = ArrayList<WorkoutRow>()
        val hr = ArrayList<HrSample>()
        val series = ArrayList<MetricSeriesRow>()
        val journal = ArrayList<JournalEntry>()

        for (i in 0 until daysCount) {
            val date = today.minusDays((daysCount - 1 - i).toLong())
            val day = date.toString()
            val wave = sin(i * 0.45)

            val totalSleep = round1((baseSleepMin + wave * 24.0 + rng.nextDouble(-12.0, 12.0)).coerceIn(300.0, 560.0))
            val efficiency = round1((88.0 + wave * 4.5 + rng.nextDouble(-2.0, 2.0)).coerceIn(74.0, 97.0))
            val deep = round1((totalSleep * 0.21 + rng.nextDouble(-6.0, 6.0)).coerceIn(40.0, 140.0))
            val rem = round1((totalSleep * 0.23 + rng.nextDouble(-6.0, 6.0)).coerceIn(50.0, 150.0))
            val light = round1((totalSleep - deep - rem).coerceAtLeast(100.0))
            val awakeMin = round1((totalSleep * (100.0 - efficiency) / efficiency).coerceIn(12.0, 70.0))
            val inBedSec = ((totalSleep + awakeMin) * 60.0).roundToLong()

            val hrv = round1((baseHrv + wave * 9.0 + rng.nextDouble(-4.0, 4.0)).coerceIn(24.0, 140.0))
            val rhr = (baseRhr - (wave * 2.5).toInt() + rng.nextInt(-1, 2)).coerceIn(40, 82)
            val recovery = round1((baseRecovery + wave * 11.0 + rng.nextDouble(-4.0, 4.0)).coerceIn(18.0, 98.0))
            val targetStrain21 = (baseStrain + (if (i % 2 == 0) 1.8 else -1.1) + rng.nextDouble(-0.6, 0.6)).coerceIn(4.0, 19.5)
            // WhoopStore DailyMetric.strain stores 0..100 Effort; TodayDialSources.kt:248 multiplies by 21/100 to display 0..21 Strain.
            val strain = round1((targetStrain21 / com.noop.domain.GooseLogic.EFFORT_TO_WHOOP_FACTOR).coerceIn(0.0, 100.0))

            // Anchor wake cleanly at 06:45 local time so today's night is already settled during the walkthrough
            val wake = date.atTime(6, 45).atZone(zone).toEpochSecond()
            val onset = wake - inBedSec
            if (wake <= nowSec) {
                sleeps.add(
                    SleepSession(
                        deviceId = WHOOP,
                        startTs = onset,
                        endTs = wake,
                        efficiency = efficiency,
                        restingHr = rhr,
                        avgHrv = hrv,
                        stagesJSON = stagesJson(onset, inBedSec, deep, rem, light, awakeMin),
                    ),
                )
            }

            val trains = i % 2 == 0 || i == daysCount - 1
            var dayWorkouts = 0
            if (trains) {
                val sport = sports[i % sports.size]
                val wStart = date.atTime(10, 0).atZone(zone).toEpochSecond()
                val wDur = 2_400L + (i % 3) * 600L
                val wEnd = wStart + wDur
                if (wEnd <= nowSec) {
                    val avgHr = (rhr + 84 + (i % 4) * 5).coerceIn(115, 168)
                    workouts.add(
                        WorkoutRow(
                            deviceId = WHOOP,
                            startTs = wStart,
                            endTs = wEnd,
                            sport = sport,
                            source = WHOOP,
                            durationS = wDur.toDouble(),
                            energyKcal = round1(wDur / 60.0 * 9.5),
                            avgHr = avgHr,
                            maxHr = (avgHr + 22).coerceAtMost(192),
                            strain = round1((((baseStrain * 0.72 + (i % 3) * 1.1).coerceIn(5.0, 18.0)) / com.noop.domain.GooseLogic.EFFORT_TO_WHOOP_FACTOR).coerceIn(0.0, 100.0)),
                            distanceM = if (sport == "Strength") null else round1(wDur * 2.8),
                        ),
                    )
                    dayWorkouts = 1
                }
            }

            daily.add(
                DailyMetric(
                    deviceId = WHOOP,
                    day = day,
                    totalSleepMin = totalSleep,
                    efficiency = efficiency,
                    deepMin = deep,
                    remMin = rem,
                    lightMin = light,
                    disturbances = (3 + (i % 6)),
                    restingHr = rhr,
                    avgHrv = hrv,
                    recovery = recovery,
                    strain = strain,
                    exerciseCount = dayWorkouts,
                    spo2Pct = round1(96.4 + wave * 0.6),
                    skinTempDevC = round2(wave * 0.18),
                    respRateBpm = round1(14.3 + wave * 0.5),
                ),
            )

            series.add(MetricSeriesRow(WHOOP, day, "stress", round2((1.35 - wave * 0.35).coerceIn(0.2, 2.8))))
            if (i % 7 == 0 || i == daysCount - 1) {
                series.add(MetricSeriesRow(WHOOP_NOOP, day, "fitness_age", round1(baseFitnessAge - i * 0.04)))
                series.add(MetricSeriesRow(WHOOP_NOOP, day, "vo2max_est", round1(baseVo2 + i * 0.05)))
                series.add(MetricSeriesRow(WHOOP_NOOP, day, "vitality", round1((baseVitality + i * 0.12).coerceIn(30.0, 95.0))))
                series.add(MetricSeriesRow(WHOOP_NOOP, day, "body_age", round1(baseFitnessAge - 1.5 - i * 0.03)))
            }

            // Sparse recent HR trace for last 3 days so charts/live HR views stay populated without slowing seeding
            if (i >= daysCount - 3) {
                val dayStart = date.atStartOfDay(zone).toEpochSecond()
                val dayEnd = minOf(nowSec, date.plusDays(1).atStartOfDay(zone).toEpochSecond())
                var ts = dayStart
                while (ts <= dayEnd) {
                    val inSleep = ts in onset..wake
                    val bpm = if (inSleep) rhr + (rng.nextInt(-2, 4)) else rhr + 18 + rng.nextInt(-5, 16)
                    hr.add(HrSample(deviceId = WHOOP, ts = ts, bpm = bpm.coerceIn(42, 185)))
                    ts += 600L
                }
            }

            if (i >= daysCount - 10) {
                journalQuestions.forEachIndexed { qi, q ->
                    journal.add(JournalEntry(WHOOP, day, q, (i + qi) % 2 == 0))
                }
            }
        }

        repo.upsertDailyMetrics(daily)
        repo.upsertSleepSessions(sleeps)
        repo.upsertMetricSeries(series)
        if (workouts.isNotEmpty()) repo.upsertWorkouts(workouts)
        if (journal.isNotEmpty()) repo.upsertJournal(journal)
        if (hr.isNotEmpty()) repo.insertHr(hr, clock = WriteClock.IMPORTED)
    }

    @Test
    fun seedPatientADense() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbPath = CoreBiohack.defaultDbPath(ctx)
        val zone = ZoneId.of("Australia/Perth")
        val nowSec = Instant.now().epochSecond
        val zoneWire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))

        seedWearableProfile(
            repo = WhoopRepository.from(ctx),
            deviceLabel = "WHOOP 4.0 · Patient A",
            zone = zone,
            daysCount = 30,
            rngSeed = 0xA11A_0001L,
            baseSleepMin = 455.0,
            baseHrv = 84.0,
            baseRhr = 53,
            baseRecovery = 78.0,
            baseStrain = 13.8,
            sports = listOf("Running", "Strength"),
            baseFitnessAge = 35.0,
            baseVo2 = 49.0,
            baseVitality = 72.0,
            journalQuestions = listOf("Caffeine after 4pm?", "Any alcohol?"),
        )
        CoreBiohack.ensureSchema(dbPath = dbPath, zone = zoneWire, zoneId = zone.id, nowEpochSec = nowSec)
        val vial = CoreBiohack.reconstituteVial(
            CoreBiohack.ReconstituteVialArgs(
                dbPath = dbPath,
                zone = zoneWire,
                compoundId = "bpc_157",
                label = "Vial A · 10mg/2mL",
                vialMg = 10.0,
                diluentMl = 2.0,
                targetDoseAmount = 0.25,
                targetDoseUnit = DoseUnit.MG,
                lowThresholdDoses = 4,
                shelfLifeDays = 28,
                route = Route.SUBCUTANEOUS,
                formulation = Formulation.IMMEDIATE_RELEASE,
                reconstitutedAtEpochSec = nowSec - 86_400L * 2,
                deactivatePreviousLots = true,
            ),
        )
        val store = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, dbPath, zone, 1L, null))
        try {
            store.upsertCustomCompound(
                PkCompoundSpec(
                    id = "bpc_157",
                    name = "BPC-157",
                    category = PkCompoundCategory.CUSTOM,
                    defaultRoute = Route.SUBCUTANEOUS,
                    defaultFormulation = Formulation.IMMEDIATE_RELEASE,
                    unitFamily = UnitFamily.MASS,
                    defaultDose = DoseQuantity(0.25, DoseUnit.MG),
                    model = KineticModel.Bateman1Comp(halfLifeHours = 4.0, timeToPeakHours = 0.5, bioavailability = 1.0),
                    provenance = PkProvenance(sourceTier = PkProvenanceTier.USER_CUSTOM, citation = "Synthetic walkthrough compound"),
                    qualitativeNotes = "Synthetic Gate A walkthrough compound with active reconstituted vial.",
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "walk_a_bpc_1",
                    compoundId = "bpc_157",
                    compoundName = "BPC-157",
                    doseMg = 0.25,
                    doseAmount = 0.25,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 3_600L,
                    halfLifeHours = 4.0,
                    route = Route.SUBCUTANEOUS,
                    injectionSite = "LEFT_QUAD",
                    injectionSiteSource = "userPicked",
                    lotId = vial.lotId,
                    presetId = vial.presetId,
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "walk_a_sema_1",
                    compoundId = "semaglutide_sc",
                    compoundName = "Semaglutide SC",
                    doseMg = 0.5,
                    doseAmount = 0.5,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 86_400L * 3,
                    halfLifeHours = 168.0,
                    route = Route.SUBCUTANEOUS,
                    injectionSite = "ABDOMEN_UL",
                    injectionSiteSource = "userPicked",
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "walk_a_caf_1",
                    compoundId = "caffeine",
                    compoundName = "Caffeine",
                    doseMg = 120.0,
                    doseAmount = 120.0,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 10_800L,
                    halfLifeHours = 5.0,
                    route = Route.ORAL,
                ),
            )
        } finally {
            store.close()
        }
        markOnboarded(ctx)
        assertTrue(CoreBiohack.available)
    }

    @Test
    fun seedPatientBAlternateDenver() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbPath = CoreBiohack.defaultDbPath(ctx)
        val zone = ZoneId.of("America/Denver")
        val nowSec = Instant.now().epochSecond
        val zoneWire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))

        // Distinct Denver physiology: lower HRV (~52ms), higher RHR (~64), shorter sleep (~6h22m), Cycling ONLY
        seedWearableProfile(
            repo = WhoopRepository.from(ctx),
            deviceLabel = "WHOOP 4.0 · Patient B",
            zone = zone,
            daysCount = 30,
            rngSeed = 0xB22B_0002L,
            baseSleepMin = 382.0,
            baseHrv = 52.0,
            baseRhr = 64,
            baseRecovery = 48.0,
            baseStrain = 11.4,
            sports = listOf("Cycling"),
            baseFitnessAge = 43.0,
            baseVo2 = 41.0,
            baseVitality = 58.0,
            journalQuestions = listOf("Evening stretch?", "Hydrated before ride?"),
        )
        CoreBiohack.ensureSchema(dbPath = dbPath, zone = zoneWire, zoneId = zone.id, nowEpochSec = nowSec)
        val store = CoreBiohackStore(BiohackStoreHandle(BiohackStoreMode.LIVE, dbPath, zone, 1L, null))
        try {
            store.logDose(
                DoseEvent(
                    id = "walk_b_lira_1",
                    compoundId = "liraglutide_sc",
                    compoundName = "Liraglutide SC",
                    doseMg = 1.8,
                    doseAmount = 1.8,
                    doseUnit = DoseUnit.MG,
                    takenAtEpochSec = nowSec - 14_400L,
                    halfLifeHours = 13.0,
                    route = Route.SUBCUTANEOUS,
                    injectionSite = "RIGHT_QUAD",
                    injectionSiteSource = "userPicked",
                ),
            )
            store.logDose(
                DoseEvent(
                    id = "walk_b_mag_1",
                    compoundId = "magnesium_l_threonate",
                    compoundName = "Mg L-Threonate",
                    doseMg = 2_000.0,
                    doseAmount = 2.0,
                    doseUnit = DoseUnit.G,
                    takenAtEpochSec = nowSec - 1_800L,
                    halfLifeHours = 6.0,
                    route = Route.ORAL,
                ),
            )
        } finally {
            store.close()
        }
        markOnboarded(ctx)
        assertTrue(CoreBiohack.available)
    }

    @Test
    fun seedPatientCEmptyDay1Auckland() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbPath = CoreBiohack.defaultDbPath(ctx)
        PatientSeeder.seed(PatientSeeder.Patient.C_EMPTY_DAY1, dbPath)
        markOnboarded(ctx)
        assertTrue(CoreBiohack.available)
    }

    @Test
    fun seedPatientWWhoopOnly() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbPath = CoreBiohack.defaultDbPath(ctx)
        val zone = ZoneId.of("UTC")
        val nowSec = Instant.now().epochSecond
        val zoneWire = CoreGooseWire.ZoneRecord.of(zone, Instant.ofEpochSecond(nowSec))

        // Distinct WHOOP-only athlete: 30 nights, high HRV (~96ms), RHR ~48, ~8h15m sleep, Swimming + Rowing, 0 doses/vials/labs
        seedWearableProfile(
            repo = WhoopRepository.from(ctx),
            deviceLabel = "WHOOP 4.0 · Patient W",
            zone = zone,
            daysCount = 30,
            rngSeed = 0xC33C_0003L,
            baseSleepMin = 495.0,
            baseHrv = 96.0,
            baseRhr = 48,
            baseRecovery = 88.0,
            baseStrain = 16.2,
            sports = listOf("Swimming", "Rowing"),
            baseFitnessAge = 29.0,
            baseVo2 = 56.0,
            baseVitality = 84.0,
            journalQuestions = listOf("Cold shower?", "Morning sunlight?"),
        )
        // Intentionally 0 doses, 0 vials, 0 labs — pure traditional WHOOP alternative proof!
        CoreBiohack.ensureSchema(dbPath = dbPath, zone = zoneWire, zoneId = zone.id, nowEpochSec = nowSec)
        markOnboarded(ctx)
        assertTrue(CoreBiohack.available)
    }
}
