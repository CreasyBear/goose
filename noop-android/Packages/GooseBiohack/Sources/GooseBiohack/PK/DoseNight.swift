/// Swift port of `biohack-core` `DoseNight.kt`: which night a dose belongs to. A night is named by its local wake
/// date; a dose before 05:00 belongs to the night it falls in, any later dose to the night that follows. The zone is
/// the dose's saved zone, never the host's.
package enum DoseNight {
    package static let postMidnightEndHour = 5

    package static func isPostMidnightPreSleep(takenAtEpochSec: Int64, zone: PkZone) -> Bool {
        zone.hourMinute(atEpoch: takenAtEpochSec).hour < postMidnightEndHour
    }

    package static func wakeDate(takenAtEpochSec: Int64, zone: PkZone) -> PkLocalDate {
        let doseDate = PkLocalDate(epochSec: takenAtEpochSec, zone: zone)
        return isPostMidnightPreSleep(takenAtEpochSec: takenAtEpochSec, zone: zone) ? doseDate : doseDate.plusDays(1)
    }

    /// The calendar evening the night starts on (the day before its wake date).
    package static func eveningDate(takenAtEpochSec: Int64, zone: PkZone) -> PkLocalDate {
        wakeDate(takenAtEpochSec: takenAtEpochSec, zone: zone).plusDays(-1)
    }
}

/// Where the "sleep onset" instant on a dose's night came from. Only `measured` is a measured onset.
enum DoseNightOnsetSource: String, Sendable, Hashable, CaseIterable {
    case measured = "MEASURED", loggedBedtime = "LOGGED_BEDTIME", planned = "PLANNED"
}
