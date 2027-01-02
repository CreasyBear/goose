import Foundation

/// What the clock of one strap has said about itself, over all connections, and the time that its records have by it. The one
/// place that turns the second in a record or an event into a time.
///
/// A record has the second that the strap's clock showed when it was written. The clock can be set after that, and a strap that
/// ran empty begins in 1970 again. So the answer of today says nothing about a record from before. Each answer is kept, and a
/// record belongs to the clock by which it lies between the last answer of the one before and the first answer of the next.
///
/// **A second that can be a time by itself** goes by the newest clock that it fits. **One that cannot,** such as one of 1970, gets
/// a time only when exactly one clock gives it one. Otherwise nobody knows its day.
///
/// A clock that was off by less than a day leaves a record its own second (`histStaleClockThresholdSec`), and an event not.
public struct StrapTimes: Hashable, Sendable {
    /// The strap's second and the phone's, heard at one moment.
    public struct Reading: Hashable, Sendable {
        public let device: Int, wall: Int
        public init(device: Int, wall: Int) { (self.device, self.wall) = (device, wall) }
        /// The phone's time less the strap's.
        public var behind: Int { wall - device }
    }

    /// The answers of one clock. It ran like this from some moment after the `last` of the one before.
    private struct Clock: Hashable, Sendable { var first: Reading, last: Reading }
    /// Oldest first.
    private var clocks: [Clock] = []
    /// The records that these times are for are known to be of this one clock (`clocks(ofKept:)`).
    private var isChosen = false

    /// An answer this close to the first one is of the same clock. Goose sets a clock that is two seconds off, and an event is dated to
    /// the second. So one that has drifted further, and one that was set, begins anew.
    private static let sameWithinSec = 1
    /// The oldest ones go. Each time that a clock is set there is one more.
    private static let mostClocks = 32
    /// How far a time can lie outside of the answers: the clock has drifted since, and an answer takes a moment.
    private static let slackSec = 60

    public init(_ readings: [Reading] = []) {
        for reading in readings.sorted(by: { ($0.wall, $0.device) < ($1.wall, $1.device) }) {
            if let first = clocks.last?.first, abs(first.behind - reading.behind) <= Self.sameWithinSec {
                clocks[clocks.count - 1].last = reading
            } else {
                clocks.append(Clock(first: reading, last: reading))
            }
        }
        if clocks.count > Self.mostClocks { clocks.removeFirst(clocks.count - Self.mostClocks) }
    }

    /// All that is needed to make it again, oldest first.
    public var readings: [Reading] { clocks.flatMap { $0.first == $0.last ? [$0.first] : [$0.first, $0.last] } }
    public var latest: Reading? { clocks.last?.last }
    /// Changes when a record can have another time than before. The newest answer of the newest clock does not change one.
    public var grounds: String {
        clocks.enumerated().map { place, clock in
            "\(clock.first.device):\(clock.first.wall)" + (place + 1 < clocks.count ? "-\(clock.last.wall)" : "")
        }.joined(separator: ",")
    }

    /// With more answers.
    public func hearing(_ more: [Reading]) -> StrapTimes { StrapTimes(readings + more) }

    /// Without what is later than `now`: a phone whose own clock was wrong heard that. Only to read by. It can also be `now` that is
    /// wrong, and then the others are needed again.
    public func known(at now: Int) -> StrapTimes { StrapTimes(readings.filter { $0.wall <= now + Self.slackSec }) }

    /// Whether the strap has said its time since `moment`. What it wrote before that is then of a clock that is known, or of one
    /// that nobody ever heard. Without it the strap can have run empty since the last answer.
    public func isHeard(since moment: Int) -> Bool { latest.map { $0.wall + Self.slackSec >= moment } ?? false }

    /// The time of a record and of an event with the strap's second `sec` that the phone got at `readAt`. Nil when no clock gives
    /// one, or when a second that can be no time has more than one, or when the strap was silent for a day before it was read.
    public func time(of sec: Int, readAt: Int) -> (record: Int, event: Int)? {
        var found: [(record: Int, event: Int)] = []
        // The newest clock first. Two that give nearly the same time are one answer, such as a clock before and after some drift.
        for place in clocks.indices.reversed() {
            let behind = clocks[place].first.behind, event = sec + behind
            guard holds(place, lowest: event, highest: event, readAt: readAt),
                  !found.contains(where: { abs($0.event - event) <= 2 * Self.slackSec }) else { continue }
            found.append((record: sec + recordShift(behind: behind), event: event))
        }
        if isPlausibleHistoricalUnix(sec, wallNow: readAt) { return found.first }
        return found.count == 1 && (isChosen || isHeard(since: readAt - 86_400)) ? found[0] : nil
    }

    /// Whether something from `lowest` to `highest`, by the clock at `place`, lies within the time of that clock and before `readAt`.
    private func holds(_ place: Int, lowest: Int, highest: Int, readAt: Int) -> Bool {
        let from = place > 0 ? clocks[place - 1].last.wall - Self.slackSec : .min
        let until = min(readAt, place + 1 < clocks.count ? clocks[place + 1].first.wall : .max) + Self.slackSec
        return lowest >= max(from, MIN_PLAUSIBLE_UNIX) && highest <= until
    }

    // MARK: - Records that were kept without a day

    /// A record or event whose second can be no time, as it was kept.
    public struct Kept: Sendable {
        let sec: Int, readAt: Int, isEvent: Bool
        public init(sec: Int, readAt: Int, isEvent: Bool = false) { (self.sec, self.readAt, self.isEvent) = (sec, readAt, isEvent) }
    }

    /// From one start of the strap to the next.
    private struct Run {
        var lowest: Int, highest: Int, readAt: Int
        /// The largest second less the time at which the phone got it.
        var closest: Int
    }

    /// For each of `kept`, in the order in which the strap handed them over, the one clock by which it was written, or nil when that
    /// is not known. Whole runs are judged, because a single second says little: one of 1970 fits nearly every strap that ever ran
    /// empty.
    ///
    /// A run has a clock when only one fits all of it, when no other run can have the same one, and when the strap has said its time
    /// since. A strap that ran empty two times between two answers has shown the same seconds twice, and then nobody can tell.
    ///
    /// An answer that is ahead of the phone does not say which of the two is wrong. It counts once the strap's clock has gone back
    /// after it, which only happens when somebody set it.
    public func clocks(ofKept kept: [Kept]) -> [StrapTimes?] {
        var runs: [Run] = [], runOf: [Int?] = [], before = 0
        for one in kept {
            if one.isEvent {
                // It says nothing about where a run ends: a live one can come between old records.
                runOf.append(!runs.isEmpty && abs(one.sec - before) <= 3_600 ? runs.count - 1 : nil)
                continue
            }
            before = one.sec
            if let run = runs.last, one.sec >= run.highest - 120 {
                runs[runs.count - 1] = Run(lowest: min(run.lowest, one.sec), highest: max(run.highest, one.sec),
                                           readAt: max(run.readAt, one.readAt), closest: max(run.closest, one.sec - one.readAt))
            } else {
                runs.append(Run(lowest: one.sec, highest: one.sec, readAt: one.readAt, closest: one.sec - one.readAt))
            }
            runOf.append(runs.count - 1)
        }
        let fitting = runs.map { run in
            clocks.indices.filter { place in
                let behind = clocks[place].first.behind
                let isCertain = behind >= 0
                    || (place + 1 < clocks.count && clocks[place + 1].first.device < clocks[place].last.device)
                return isCertain && run.closest + behind <= Self.slackSec
                    && holds(place, lowest: run.lowest + behind, highest: run.highest + behind, readAt: run.readAt)
            }
        }
        let clockOf = fitting.enumerated().map { number, places -> StrapTimes? in
            guard places.count == 1, isHeard(since: runs[number].readAt),
                  !fitting.enumerated().contains(where: { $0.offset != number && $0.element.contains(places[0]) }) else { return nil }
            var only = StrapTimes([clocks[places[0]].first])
            only.isChosen = true
            return only
        }
        return runOf.map { $0.flatMap { clockOf[$0] } }
    }
}

/// How far a record is moved for a strap that is `behind`. Up to a day not at all. Above that in steps of five minutes, so that a
/// record that comes again meets the same row, though the strap's answer is a second or two another one.
func recordShift(behind: Int) -> Int {
    guard abs(behind) > histStaleClockThresholdSec else { return 0 }
    let grid = 300
    // Rounds halves away from zero.
    return (behind >= 0 ? behind + grid / 2 : behind - grid / 2) / grid * grid
}
