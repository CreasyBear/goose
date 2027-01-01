// What the Strap page says about the battery, the sync and the strap's clock. The Kotlin twin is `GooseFormatterStrap.kt`, and the same
// table holds the two together. The strap's state is `GooseStrapState`, and its alarm `GooseStrapAlarm`.

extension GooseFormatter {
    /// Under `batteryLasts`, what that rests on: the user's own use since the last charge, or what a strap of this kind usually does.
    public static func batteryRate(isMeasured: Bool) -> String { isMeasured ? "At the rate since charging" : "At the usual rate of this strap" }

    /// The unit of the plot of the charge.
    public static let batteryUnit = "%, est. after now"

    /// Under the plot: `Charged Sun 20 Dec, 20:00, from 22%`. `from` is the charge before, when the strap told it.
    public static func batteryCharged(_ moment: Int64, from: Double?, zone: PkZone, today: PkLocalDate) -> String {
        "Charged \(dateTime(moment, zone: zone, today: today))" + (from.map { ", from \(percent($0).text)" } ?? "")
    }

    /// From when on something is still to come: `Since 20:56`, `Since Sun 20 Dec, 23:10`
    public static func since(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String { "Since \(timeOrDate(moment, zone: zone, today: today))" }

    /// What both clocks said at one moment: `Strap 07:12, phone 09:40`. With their dates when one of the two is not today.
    public static func bothClocks(strap: Int64, phone: Int64, zone: PkZone, today: PkLocalDate) -> String {
        let areToday = [strap, phone].allSatisfy { PkLocalDate(epochSec: $0, zone: zone) == today }
        func at(_ moment: Int64) -> String { areToday ? time(moment, zone: zone) : dateTime(moment, zone: zone, today: today) }
        return "Strap \(at(strap)), phone \(at(phone))"
    }

    /// When Goose set the strap's clock, and by how much: `Set Thu 3 Dec, 07:12, by 40 s`, `Set Thu 3 Dec, 07:12, by 2h 10m`
    public static func clockSet(_ moment: Int64, bySec: Int64, zone: PkZone, today: PkLocalDate) -> String {
        let size = bySec.magnitude
        let words = size < 60 ? "\(size) s" : duration(minutes: Double(size) / 60).text
        return "Set \(dateTime(moment, zone: zone, today: today)), by \(words)"
    }

    private static func timeOrDate(_ moment: Int64, zone: PkZone, today: PkLocalDate) -> String {
        PkLocalDate(epochSec: moment, zone: zone) == today ? time(moment, zone: zone) : dateTime(moment, zone: zone, today: today)
    }
}
