import Foundation
import GooseBiohack

public struct DayWindow: Sendable, Equatable {
    public let interval: DateInterval

    public init(for isoDate: String, in timeZone: TimeZone) {
        interval = Self.civilInterval(for: isoDate, in: timeZone)
    }

    /// Civil membership includes the opening midnight and excludes the next midnight.
    func containsExclusive(_ date: Date) -> Bool {
        date >= interval.start && date < interval.end
    }

    /// The ISO date must name a civil day that exists in the supplied zone.
    public static func civilInterval(for isoDate: String, in timeZone: TimeZone) -> DateInterval {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let parts = isoDate.split(separator: "-").compactMap { Int($0) }
        precondition(parts.count == 3, "Expected an ISO civil date")
        let noon = calendar.date(from: DateComponents(year: parts[0], month: parts[1], day: parts[2], hour: 12))!
        let interval = calendar.dateInterval(of: .day, for: noon)!
        precondition(PkLocalDate(epochSec: Int64(noon.timeIntervalSince1970), zone: .timeZone(timeZone)).description == isoDate,
                     "The civil day must exist in this time zone")
        return interval
    }

    public static func logicalDay(at instant: Date, in timeZone: TimeZone) -> String {
        DoseDueSlots.logicalDay(nowSec: Int64(instant.timeIntervalSince1970.rounded(.down)), zone: .timeZone(timeZone)).description
    }
}
