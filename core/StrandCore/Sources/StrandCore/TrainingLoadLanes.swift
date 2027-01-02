import Foundation
import StrandAnalytics
import WhoopStore

/// The Strength and Cardio lane readings, computed as of any day.
package enum TrainingLoadLanes: Sendable {
    package static let lookbackDays = LaneEngine.dependencyDays + TrainingLoad.baselineWindow

    package struct CardioSeries: Sendable {
        package let byDay: [String: Double]
        package let unknownDays: Set<String>
        package let measured: Bool
        package let activity: LaneActivity
    }

    package static func strengthByDay(_ workouts: [HevyWorkout], tzOffsetSeconds: Int) -> [String: Double] {
        StrengthSession.weightedSetsByDay(workouts, tzOffsetSeconds: tzOffsetSeconds)
    }

    package static func strengthActivity(_ workouts: [HevyWorkout], tzOffsetSeconds: Int) -> LaneActivity {
        var sessions: [String: Int] = [:]
        var minutes: [String: Double] = [:]
        for workout in workouts {
            let day = AnalyticsEngine.dayString(workout.startTs, offsetSec: tzOffsetSeconds)
            sessions[day, default: 0] += 1
            minutes[day, default: 0] += Double(max(0, workout.endTs - workout.startTs)) / 60
        }
        return LaneActivity(sessionsByDay: sessions, minutesByDay: minutes)
    }

    package static func cardioActivity(sessions: [UnifiedTrainingSession], duplicates: Set<String>,
                                      tzOffsetSeconds: Int) -> LaneActivity {
        var count: [String: Int] = [:]
        var minutes: [String: Double] = [:]
        for session in sessions where session.kind != .strength && !duplicates.contains(session.id) {
            let window = session.row.endTs - session.row.startTs
            guard window >= CardioLoadPricing.cardioLoadMinimumSeconds else { continue }
            let day = AnalyticsEngine.dayString(session.row.startTs, offsetSec: tzOffsetSeconds)
            count[day, default: 0] += 1
            minutes[day, default: 0] += (session.row.durationS ?? Double(window)) / 60
        }
        return LaneActivity(sessionsByDay: count, minutesByDay: minutes)
    }

    package static func readinessContext(strengthWorkouts: [HevyWorkout], cardio: CardioSeries, today: String,
                                        tzOffsetSeconds: Int) -> ReadinessLoadContext {
        let strengthByDay = strengthByDay(strengthWorkouts, tzOffsetSeconds: tzOffsetSeconds)
        let strengthActivity = strengthActivity(strengthWorkouts, tzOffsetSeconds: tzOffsetSeconds)
        let strengthDay = LaneEngine.readingDay(today: today,
                                                hasActivityToday: (strengthActivity.sessionsByDay[today] ?? 0) > 0)
        let cardioDay = LaneEngine.readingDay(today: today,
                                              hasActivityToday: (cardio.activity.sessionsByDay[today] ?? 0) > 0)
        let strength = LaneEngine.reading(dailyByDay: strengthByDay, activity: strengthActivity,
                                          lane: .strength, through: strengthDay)
        let cardioReading = LaneEngine.reading(dailyByDay: cardio.byDay, unknownDays: cardio.unknownDays,
                                               activity: cardio.activity, lane: .cardio, through: cardioDay)
        return ReadinessLoadContext(lanes: [
            ReadinessLoadContext.Lane(kind: .strength, reading: strength, dailyByDay: strengthByDay),
            ReadinessLoadContext.Lane(kind: .cardio, reading: cardioReading, dailyByDay: cardio.byDay,
                                      unknownDays: cardio.unknownDays)
        ])
    }

    package static func readingDay(monday: String, today: String, hasActivityToday: Bool) -> String {
        min(WeeklyDigestEngine.addDays(monday, 6),
            LaneEngine.readingDay(today: today, hasActivityToday: hasActivityToday))
    }

    package static func inLastSeven<T>(_ items: [T], through day: String, tzOffsetSeconds: Int,
                                      start: (T) -> Int) -> [T] {
        let cutoff = WeeklyDigestEngine.addDays(day, -6)
        return items.filter {
            let itemDay = AnalyticsEngine.dayString(start($0), offsetSec: tzOffsetSeconds)
            return itemDay >= cutoff && itemDay <= day
        }
    }

    package static func lastSeven(_ values: [String: Double], through day: String) -> Double {
        var total = 0.0
        var cursor = day
        for _ in 0..<7 {
            total += values[cursor] ?? 0
            cursor = WeeklyDigestEngine.addDays(cursor, -1)
        }
        return total
    }

    package static func lastSevenContainsUnknown(_ unknownDays: Set<String>, through day: String) -> Bool {
        var cursor = day
        for _ in 0..<7 {
            if unknownDays.contains(cursor) { return true }
            cursor = WeeklyDigestEngine.addDays(cursor, -1)
        }
        return false
    }

    package static func comparisonTrend(_ reading: LaneReading) -> LoadTrend? {
        reading.band == nil ? nil : reading.trend
    }
}
