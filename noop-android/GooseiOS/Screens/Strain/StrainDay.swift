import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

// What the pages about strain and sessions read, and which of the formatter's words belongs to it. The twin of `StrainDayData.kt`.
// Every figure is the core's. What stands here beside it is a sum of the sessions that are listed on the same page.

/// One session as every page shows it: the stored row and the core's figure for its energy.
struct GooseSession: Identifiable, Sendable {
    let row: WorkoutRow
    let energy: WorkoutEnergyEstimate.Resolved?

    var id: String { StrainAndWorkoutsScreen.energyKey(row) }
    var name: String { WorkoutSource.editableSport(row.sport) }
    var start: Int64 { Int64(row.startTs) }
    var end: Int64 { Int64(row.endTs) }
    /// Without its pauses.
    var seconds: Double {
        let elapsed = Double(max(0, row.endTs - row.startTs))
        guard let active = row.durationS, active.isFinite, active >= 0 else { return elapsed }
        return min(active, elapsed)
    }
    var minutes: Double { seconds / 60 }
    /// Its strain, 0 to 21. One without has not enough heart rate for it.
    var strain: GooseShown {
        StrainAndWorkoutsScreen.validStrain(row).map { .value(GooseFormatter.strain($0)) } ?? .missing(.notEnoughHeartRate)
    }

    var isFromWhoop: Bool { WorkoutSource.classify(row.source) == .whoop }
    var hasImportedEnergy: Bool { isFromWhoop && energy?.provenance == .recorded }

    /// Inclusive civil dates in the captured zone. Use the checked range read so a failed query
    /// cannot become an empty list and a pinned session never re-anchors on the phone clock.
    static func rows(since first: Int64, reader: StoreReader, now: Date, zone: PkZone) async throws -> [WorkoutRow] {
        let start = PkLocalDate(epochSec: first, zone: zone)
        let today = PkLocalDate(epochSec: Int64(now.timeIntervalSince1970), zone: zone)
        let days = today.epochDay - start.epochDay + 1
        guard days > 0 else { return [] }
        let end = start.plusDays(days).atStartOfDay(zone)
        let rows = try await reader.rawWorkoutRowsChecked(from: Int(first), to: Int(end), dismissedDetectedSpans: [])
        let sessions = WorkoutSource.dedupCrossSource(rows).filter { first <= $0.startTs && $0.startTs < end }
        return await WorkoutHeartRateFills.overlay(sessions.sorted { $0.startTs > $1.startTs }, store: reader.store)
    }

    /// The same, each with its energy.
    static func read(since first: Int64, reader: StoreReader, now: Date, zone: PkZone) async throws -> [GooseSession] {
        var sessions: [GooseSession] = []
        for row in try await rows(since: first, reader: reader, now: now, zone: zone) {
            sessions.append(GooseSession(row: row, energy: try await CoreRead.workoutEnergy(of: row, reader: reader)))
        }
        return sessions
    }
}

/// A sum over sessions, and how many of them it rests on.
struct GooseSessionSum: Sendable {
    let value: Double
    let count: Int
    /// All of them came from a WHOOP import with this figure.
    var isImported = false
    /// Without heart rate in one of them, it is an estimate.
    var isEstimated = false

    static func energy(_ sessions: [GooseSession]) -> GooseSessionSum? {
        let known = sessions.compactMap { session in session.energy.map { (imported: session.hasImportedEnergy, energy: $0) } }
        guard !known.isEmpty else { return nil }
        return GooseSessionSum(value: known.reduce(0) { $0 + $1.energy.kcal }, count: known.count,
                               isImported: known.allSatisfy { $0.imported },
                               isEstimated: known.contains { $0.energy.withoutHeartRate })
    }

    static func minutes(_ sessions: [GooseSession]) -> GooseSessionSum? {
        // Whole minutes of each, so that the sum is that of the rows on the page.
        sessions.isEmpty ? nil : GooseSessionSum(value: sessions.reduce(0) { $0 + $1.minutes.rounded(.toNearestOrAwayFromZero) }, count: sessions.count)
    }
}

enum StrainReadError: Error { case profileChanged }

/// Only seconds scored against these exact limits belong under their labels.
extension StrainScorer.EffortResult {
    func measuredSeconds(in zones: HRZoneSet?) -> [Int]? {
        guard let zones, zones.maxHR == hrMax, zones.restingHR == restingHR,
              zoneScheme == StrainScorer.ZoneScheme.hrr50.rawValue,
              let seconds = zoneSeconds, seconds.count == 6, seconds.allSatisfy({ $0 >= 0 }),
              creditedSeconds > 0, seconds.reduce(0, +) == creditedSeconds else { return nil }
        return seconds
    }
}

/// What the Strain page of one day asks of the core beside the day itself.
struct StrainDay: Sendable {
    /// How many days "All sessions" counts here.
    static let listedDays = 30

    /// The day's own, and those of the days before it, both the newest first.
    var sessions: [GooseSession] = []
    var earlier: [GooseSession] = []
    var inLast30Days = 0
    /// The day's score with its line through the day. The core counts it from midnight to midnight.
    var effort: CoreRead.DayEffortOutput?
    /// The end of the day that the line runs over.
    var lineEnd = 0
    var zones: HRZoneSet?
    /// Seconds under zone 1 and in zones 1 to 5 in the day's sessions, as the core counts each. Empty when none has enough heart rate.
    var zoneSeconds: [Int] = []
    /// One session or more is not in `zoneSeconds`.
    var isZonesPartial = false
    var steps: Double?

    static func read(_ day: PkLocalDate, today: PkLocalDate, zone: PkZone, body: BodyDetails, reader: StoreReader, now: Date) async throws -> StrainDay {
        let iso = day.description
        let revision = CoreAnalysis.loadLastProfile(from: reader.store).bodyRevision
        var out = StrainDay()
        let first = DoseDueSlots.logicalDayWindow(day.plusDays(-Int64(listedDays)), zone: zone).start
        let listed = try await GooseSession.read(since: first, reader: reader, now: now, zone: zone)
        func dayOf(_ session: GooseSession) -> PkLocalDate { DoseDueSlots.logicalDay(nowSec: session.start, zone: zone) }
        out.sessions = listed.filter { dayOf($0) == day }
        out.earlier = Array(listed.filter { dayOf($0) < day }.prefix(3))
        out.inLast30Days = listed.filter { dayOf($0) > today.plusDays(-Int64(listedDays)) }.count

        let age = body.ageYears ?? 0, highest = body.maxHeartRate ?? 0
        out.effort = try await CoreRead.dayEffortChecked(day: iso, hrMaxOverride: highest, age: age, curve: true, reader: reader, now: now)
        let logicalWindow = DoseDueSlots.logicalDayWindow(day, zone: zone)
        if let start = out.effort?.windowStart, Int64(start) == logicalWindow.start {
            out.lineEnd = Int(logicalWindow.end)
        } else {
            out.lineEnd = HostTimeZone.dayBoundsEpoch(forDayKey: iso)?.end ?? Int(logicalWindow.end)
        }
        out.zones = try await CoreRead.heartRateZones(for: iso, reader: reader)
        for session in out.sessions {
            let row = session.row
            let scored = try await CoreRead.workoutEffortChecked(start: row.startTs, end: row.endTs, source: row.source, sport: row.sport,
                                                                 hrMaxOverride: highest, age: age, reader: reader)
            guard let seconds = scored?.effort.measuredSeconds(in: out.zones) else {
                out.isZonesPartial = true
                continue
            }
            out.zoneSeconds = out.zoneSeconds.isEmpty ? seconds : zip(out.zoneSeconds, seconds).map { $0 + $1 }
        }
        out.steps = try await CoreRead.seriesChecked(.steps, from: iso, to: iso, reader: reader, now: now).first?.value
        try Task.checkCancellation()
        guard revision == CoreAnalysis.loadLastProfile(from: reader.store).bodyRevision else { throw StrainReadError.profileChanged }
        return out
    }

    /// The line of strain through the day, 0 to 21.
    var line: [GooseDayLineReading] {
        (effort?.curve ?? []).compactMap { point in
            guard point.count == 2, let strain = GooseLiveInputs.whoopStrain(fromEffort: point[1]) else { return nil }
            return GooseDayLineReading(at: Int64(point[0]), value: strain)
        }
    }

    var energy: GooseSessionSum? { .energy(sessions) }
    var active: GooseSessionSum? { .minutes(sessions) }
    /// The session with the highest heart rate of the day.
    var peak: GooseSession? { sessions.filter { $0.row.maxHr != nil }.max { ($0.row.maxHr ?? 0) < ($1.row.maxHr ?? 0) } }
    var metres: GooseSessionSum? {
        let known = sessions.compactMap(\.row.distanceM).filter { $0 > 0 }
        return known.isEmpty ? nil : GooseSessionSum(value: known.reduce(0, +), count: known.count)
    }
}

// MARK: - What the page says

/// Which of the formatter's words belongs to what the core answered about a day's strain. No number is made here.
enum StrainWords {
    /// The strain of the day, or why there is none, as the row on Today says it.
    @MainActor static func strain(_ bundle: GooseSnapshotBundle, isToday: Bool, isPaired: Bool) -> GooseShown {
        if let strain = bundle.today.metrics.dayStrain, strain.isFinite { return .value(GooseFormatter.strainOf21(strain)) }
        return TodayMetrics.rows(bundle, isToday: isToday, isPaired: isPaired).first { $0.kind == .strain }?.shown ?? .missing(.notLoaded)
    }

    /// Against the average of the seven days before it, which leaves out rest and sick days. The core has no average of too few.
    static func against7Days(_ strain: Double, _ bundle: GooseSnapshotBundle) -> GooseShown {
        guard let leftOut = bundle.baselineExcludedDays, let day = PkLocalDate(iso: bundle.today.dayIso) else { return .missing(.notLoaded) }
        let first = day.plusDays(-7).description, last = day.description
        let before = bundle.inputs.trends.days.filter { $0.dayIso >= first && $0.dayIso < last && !leftOut.contains($0.dayIso) }
            .compactMap { $0.finished.dayStrain }.filter(\.isFinite)
        guard let mean = GooseBaselineStats.trailingMean(before.map(Optional.some), excludingNewest: false) else {
            return .missing(.tooFewDays(have: before.count, need: MeanStretch.week.daysNeeded))
        }
        let difference = GooseFormatter.difference(strain - mean, decimals: 1, against: "").parts[0].number
        return .value(GooseReadout(parts: [GooseReadoutPart(number: difference)]))
    }

    /// The days of the plot, each on the scale of 0 to 21.
    static func days(_ bundle: GooseSnapshotBundle, on day: PkLocalDate, count: Int, shown: GooseShown) -> [GooseNight] {
        (0..<count).reversed().map { back in
            let one = day.plusDays(-Int64(back)), score = bundle.scores[one.description]
            // The column of the page's day is the figure over it.
            if back == 0 {
                guard let strain = bundle.today.metrics.dayStrain else { return GooseNight(day: one, shown: shown, height: 0) }
                return GooseNight(day: one, shown: .value(GooseFormatter.strain(strain)), height: strain / 21)
            }
            guard let strain = GooseLiveInputs.whoopStrain(fromEffort: score?.effort?.value) else {
                return GooseNight(day: one, shown: .missing(score?.isBeingWorkedOut == true ? .beingWorkedOut : .notEnoughHeartRate), height: 0)
            }
            return GooseNight(day: one, shown: .value(GooseFormatter.strain(strain)), height: strain / 21)
        }
    }

    /// `7 days scored, average 12.4`, and what the average leaves out: a day that is not over, and rest and sick days. When the days are
    /// of two kinds it is of those Goose scored, and the others are counted.
    static func summary(_ bundle: GooseSnapshotBundle, on day: PkLocalDate, today: PkLocalDate? = nil, count: Int) -> [String] {
        guard let leftOut = bundle.baselineExcludedDays else { return [GooseMissing.notLoaded.text] }
        var own: [Double] = [], imported: [Double] = [], out = 0
        for back in 0..<count {
            let one = day.plusDays(-Int64(back)), iso = one.description
            if let today, one >= today { continue }
            guard let score = bundle.scores[iso]?.effort, !score.isOpen, let strain = GooseLiveInputs.whoopStrain(fromEffort: score.value) else { continue }
            if leftOut.contains(iso) { out += 1 } else if score.source == .imported { imported.append(strain) } else { own.append(strain) }
        }
        let isMixed = !own.isEmpty && !imported.isEmpty, averaged = isMixed ? own : own + imported, stretch = MeanStretch(days: count)
        var lines: [String] = []
        if let mean = stretch.mean(averaged) {
            lines.append(GooseFormatter.daysScored(averaged.count, average: GooseFormatter.strain(mean), imported: isMixed ? imported.count : 0))
        } else {
            lines.append(GooseMissing.tooFewDays(have: averaged.count, need: stretch.daysNeeded).text)
            if isMixed { lines.append(GooseFormatter.daysScored(0, average: GooseFormatter.strain(0), imported: imported.count)) }
        }
        if let words = GooseFormatter.restOrSickLeftOut(out) { lines.append(words) }
        return lines
    }

    /// Which rate is missing when that is why there is no strain, or that the resting one is of other nights. Nothing on an ordinary day.
    static func restsOn(_ bundle: GooseSnapshotBundle) -> String? {
        guard let night = bundle.night, !night.readFailed else { return nil }
        if bundle.today.metrics.dayStrain == nil {
            return switch night.effortRefusal {
            case .noMaximumHeartRate: "Strain needs your highest heart rate. Enter it or your date of birth in Profile."
            case .noRestingHeartRate: "Strain needs a resting heart rate. A night with the strap gives one."
            case .invalidReserve: "Your resting and your highest heart rate are too close to each other for a strain."
            case .noHeartRate, .tooFewReadings, .noCreditedTime, nil: nil
            }
        }
        return night.effortRestingHeartRate.map { GooseFormatter.restingHeartRate(bpm: $0.bpm, fromNights: $0.nights) }
    }

    /// Whose score it is. A day without one has nothing to name.
    static func source(_ bundle: GooseSnapshotBundle, on day: PkLocalDate) -> String? {
        guard bundle.today.metrics.dayStrain != nil, let score = bundle.scores[day.description]?.effort else { return nil }
        return switch score.source {
        case .strap: GooseFormatter.source(.strap)
        case .imported: GooseFormatter.source(.whoopImport)
        case .otherDevice: GooseFormat.scoreWords(score.source, alsoFrom: score.alsoFrom, device: score.device)
        }
    }

    /// Goose worked the day's strain out itself, so its line through the day ends at the figure. An imported one is one number.
    static func hasLine(_ bundle: GooseSnapshotBundle, on day: PkLocalDate) -> Bool {
        bundle.today.metrics.dayStrain != nil && bundle.scores[day.description]?.effort?.source != .imported
    }
}

/// The six zones as rows, zone 5 first: the name and the beats, the time of the whole, and a bar under them. Strain, a session and a live
/// session all draw these.
struct GooseZoneRow: Identifiable {
    let number: Int
    let beats: String
    let time: GooseReadout
    let seconds: Int
    let whole: Int
    var id: Int { number }

    /// `seconds` are those under zone 1 and in zones 1 to 5.
    static func all(seconds: [Int], zones: HRZoneSet?) -> [GooseZoneRow] {
        guard seconds.count == 6 else { return [] }
        let times = GooseFormatter.zoneTimes(seconds: seconds), whole = seconds.reduce(0, +)
        return (0...5).reversed().map { number in
            let limits = zones?.zones.first { $0.number == max(1, number) }
            let beats = limits.map { limits in
                number == 0 ? GooseFormatter.zoneBeats(first: nil, last: limits.firstBpm)
                    : GooseFormatter.zoneBeats(first: limits.firstBpm, last: number == 5 ? nil : limits.lastBpm)
            }
            return GooseZoneRow(number: number, beats: beats ?? GooseMissing.notLoaded.text, time: times[number], seconds: seconds[number], whole: whole)
        }
    }

    /// A session that runs, after `minutes` of it. The core counts zones 1 to 5 and not yet what lies under them, so zone 0 has no row,
    /// and what is in none of the five stays in the whole.
    static func running(seconds: [Double], minutes: Double, zones: HRZoneSet) -> [GooseZoneRow] {
        let counted = seconds.map { Int($0.rounded()) }
        return all(seconds: [max(0, Int(minutes) * 60 - counted.reduce(0, +))] + counted, zones: zones).filter { $0.number > 0 }
    }

    /// The zones that came with an import. Another app drew them, so they have no beats here. What it said nothing about has no row.
    static func all(imported: WorkoutZones.Imported) -> [GooseZoneRow] {
        let seconds = ([imported.restMinutes] + imported.minutes).map { Int(($0 * 60).rounded(.toNearestOrAwayFromZero)) }
        guard seconds.count == 6 else { return [] }
        let times = GooseFormatter.zoneTimes(seconds: seconds), whole = seconds.reduce(0, +)
        return (0...5).reversed().filter { !imported.unknownZones.contains($0) }.map { number in
            GooseZoneRow(number: number, beats: number == 0 ? "Below zone 1, or not counted" : "As the other app counted it", time: times[number],
                         seconds: seconds[number], whole: whole)
        }
    }
}

extension GooseDayLineReading {
    /// What a finger reads on the heart rate of a session: the reading nearest to `moment`, and the core's zone of it. Nothing in a
    /// silence longer than `silence`.
    static func nearest(to moment: Int64, in beats: [GooseDayLineReading], zones: HRZoneSet?,
                        within silence: Int64) -> [(name: String, shown: GooseShown)] {
        guard let beat = beats.min(by: { abs($0.at - moment) < abs($1.at - moment) }), abs(beat.at - moment) <= silence / 2,
              let bpm = beat.value else { return [] }
        return [(name: zones.map { GooseFormatter.zone($0.zoneNumber(forBPM: bpm)) } ?? "", shown: .value(GooseFormatter.heartRate(bpm: bpm)))]
    }
}
