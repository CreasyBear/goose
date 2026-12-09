package com.noop.ui.goose

import com.noop.biohack.DoseEvent
import com.noop.biohack.StackCompound
import com.noop.core.CoreFood
import com.noop.core.CoreRead
import com.noop.data.NamedWeekRange
import com.noop.data.WorkoutRow
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.random.Random

/** An invented six-week diary ending on Sunday. All timestamps use UTC. */
internal object GooseRealisticFixture {
    val today: LocalDate = LocalDate.of(2026, 12, 6)
    val zone: ZoneOffset = ZoneOffset.UTC
    val range = NamedWeekRange.containing(today, zone)
    val selected: LocalDate = range.monday.plusDays(4)
    private val dates = (41 downTo 0).map { today.minusDays(it.toLong()) }
    private val rng = Random(1642)
    val effort = dates.map { date ->
        val training = date.dayOfWeek.value in listOf(2, 5, 7)
        CoreRead.Point(date.toString(), if (training) rng.nextDouble(45.0, 79.0) else rng.nextDouble(18.0, 41.0))
    }
    val nights = dates.mapIndexed { i, date ->
        val late = date.dayOfWeek.value >= 6
        val wake = date.atTime(if (late) 8 else 6, rng.nextInt(5, 55)).toEpochSecond(zone)
        val minutes = (if (late) 480 else 444) + rng.nextInt(-48, 46)
        val previousLoad = effort.getOrNull(i - 1)?.value ?: 40.0
        val rhr = (51 + previousLoad / 12 + rng.nextDouble(-2.5, 2.5)).roundToInt()
        CoreRead.Night(wake - minutes * 60, wake, rng.nextDouble(0.88, 0.97), rhr,
            65.0 - (rhr - 53) * 1.7 + rng.nextDouble(-6.0, 6.0), false, emptyList())
    }

    val workouts = listOf(1 to "Run", 4 to "Ride", 6 to "Run").map { (offset, title) ->
        val start = range.monday.plusDays(offset.toLong()).atTime(17, 10).toEpochSecond(zone)
        WorkoutRow("training-$offset", start, start + 43 * 60, title, "manual", avgHr = 142)
    }

    fun heartRate(date: LocalDate): List<CoreRead.HeartPoint> {
        val noise = Random(date.toEpochDay())
        val training = workouts.any { it.startTs in date.atStartOfDay().toEpochSecond(zone) until date.plusDays(1).atStartOfDay().toEpochSecond(zone) }
        return (0 until 288).map { i ->
            val hour = i / 12.0
            val base = if (hour < 6.5 || hour > 22.5) 53.0 else 72.0
            val walk = 26 * exp(-((hour - 12.4) * (hour - 12.4)) / 0.3)
            val activity = if (training) 77 * exp(-((hour - 17.55) * (hour - 17.55)) / 0.23) else 0.0
            CoreRead.HeartPoint(date.atStartOfDay().toEpochSecond(zone) + i * 300, base + walk + activity + noise.nextDouble(-4.0, 4.0))
        }
    }

    val stack = listOf(StackCompound("caffeine", "Caffeine", 85.0, 5.0, "Stack: Morning"),
        StackCompound("l_theanine", "L-Theanine", 100.0, 1.2, "Stack: Morning"))
    val doses = buildList {
        for (day in 0L..6L) {
            val date = range.monday.plusDays(day)
            val breakfast = date.atTime(7, listOf(35, 52, 14, 39, 26, 58, 45)[day.toInt()]).toEpochSecond(zone)
            val members = if (day in listOf(0L, 2L, 4L)) stack else stack.take(1)
            for (member in members) add(DoseEvent("$date-${member.id}", member.id, member.name,
                member.defaultDoseMg, breakfast, member.halfLifeHours))
            if (day == 1L || day == 4L) add(DoseEvent("$date-evening", "melatonin_ir", "Melatonin", 1.0,
                date.atTime(21, 35).toEpochSecond(zone), 0.75))
        }
    }

    private val menu = listOf(
        listOf("Oats and berries", "Eggs on toast", "Yogurt and muesli"),
        listOf("Chicken rice bowl", "Lentil soup and bread", "Tuna sandwich"),
        listOf("Yogurt and fruit", "Nuts and a pear", "Hummus and crackers"),
        listOf("Salmon and potatoes", "Bean tacos", "Pasta primavera"),
    )
    val foodDays = (0L..6L).map { offset ->
        val date = range.monday.plusDays(offset)
        val meals = listOf("breakfast", "lunch", "snack", "dinner").mapIndexed { i, kind ->
            val time = date.atTime(listOf(7, 12, 15, 19)[i], rng.nextInt(10, 53)).toEpochSecond(zone)
            val kcal = listOf(440, 620, 240, 720)[i] + rng.nextInt(-60, 85)
            val totals = mapOf("energy_kcal" to kcal.toDouble(), "protein_g" to listOf(20, 35, 8, 40)[i] + rng.nextDouble(-4.0, 5.0))
            val name = menu[i][rng.nextInt(menu[i].size)]
            val entry = CoreFood.Entry("$date-$kind", time, date.toString(), kind, name.lowercase(), name,
                null, null, "1 serving", totals, null, "synthetic", null)
            CoreFood.Meal(kind, time, listOf(entry), totals)
        }
        val totals = meals.first().totals.keys.associateWith { key -> meals.sumOf { it.totals.getValue(key) } }
        CoreFood.Day(date.toString(), meals, totals, null, null)
    }
}
