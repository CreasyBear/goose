import Foundation
@testable import StrandCore

let perth = "Australia/Perth", sydney = "Australia/Sydney"

/// The moment at which a clock in `zone` showed `clock`, such as `2027-01-11 14:05`. Of a time that comes twice, the first.
func at(_ clock: String, _ zone: String) -> Int {
    let numbers = clock.split { !$0.isNumber }.map { Int($0)! }
    var calendar = Calendar(identifier: .gregorian)
    calendar.timeZone = TimeZone(identifier: zone)!
    return Int(calendar.date(from: DateComponents(year: numbers[0], month: numbers[1], day: numbers[2],
                                                  hour: numbers[3], minute: numbers[4]))!.timeIntervalSince1970)
}

func offset(_ zone: String, _ moment: Int) -> Int {
    TimeZone(identifier: zone)!.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval(moment)))
}

func rules(_ zone: String, around now: Int) -> ZoneRules {
    let known = TimeZone(identifier: zone)!
    return ZoneRules(id: zone, around: now) { known.secondsFromGMT(for: Date(timeIntervalSince1970: TimeInterval($0))) }
}

/// At home in one zone, and then wherever the phone was noted.
func places(_ home: String, since: String, _ journeys: (zone: String, at: Int)...) -> ZoneHistory {
    let start = at(since, home)
    var history = ZoneHistory(phone: rules(home, around: start), now: start)
    for journey in journeys { history.note(rules(journey.zone, around: journey.at), seenAt: journey.at) }
    return history
}
