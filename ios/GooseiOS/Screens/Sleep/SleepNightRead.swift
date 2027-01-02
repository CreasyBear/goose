import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

/// What the page of a night reads beside its bundle: the nights before it, how the night was recorded, and the day's naps. Every
/// number is the core's. The twin of `SleepNightRead` in `SleepUiState.kt`.
struct SleepNightRead: Sendable {
    /// What is usual for one stage, for this night.
    struct Usual: Sendable {
        let range: UsualRange
        /// The average of the seven days before, or nothing when too few of them have a night.
        let before: Double?
        /// The nights before, the newest first, six at most.
        let earlier: [Double]
    }

    /// The core looks for the last 28 nights with a reading. This many days hold them, also after a break from the strap.
    private static let daysBefore: Int64 = 180

    var usual: [GooseNightStageKind: Usual] = [:]
    var asleep: [String: CoreRead.Point] = [:]
    var performance: [String: CoreRead.Point] = [:]
    var leftOut: Set<String> = []
    var needed: Double?
    var hrv: CoreRead.NightReading?
    var restingHeartRate: CoreRead.NightReading?
    /// How the strap recorded this night. Nothing for a night it did not record.
    var recorded: SleepNightProvenance?
    var naps: [CoreRead.Nap] = []

    static func read(_ day: PkLocalDate, night: NightRef?, zone: PkZone, reader: StoreReader, now: Date) async throws -> SleepNightRead {
        let iso = day.description, first = day.plusDays(-daysBefore).description
        let row = try await CoreRead.dayChecked(iso, reader: reader, now: now)
        let traits = try await reader.restTraitsChecked(from: iso, to: iso)
        var read = SleepNightRead(hrv: row?.hrvReading, restingHeartRate: row?.restingHrReading)
        let leftOut = try await CoreRead.daysLeftOut(from: first, to: iso, reader: reader)
        read.leftOut = leftOut
        read.asleep = Dictionary(
            try await CoreRead.seriesChecked(.sleepMinutes, from: first, to: iso, reader: reader, now: now).map { ($0.day, $0) },
            uniquingKeysWith: { $1 }
        )
        let selectedPoint = read.asleep[iso]
        let selectedSleep = row?.sleepMinutes ?? selectedPoint?.value
        // A settled night can have its own stored target without a usable multi-night debt ledger.
        // Only the selected date qualifies. A carried target or a population default belongs elsewhere.
        if let selectedSleep, selectedSleep.isFinite, selectedSleep > 0,
           row?.sleepSettled != false, selectedPoint?.isOpen != true {
            read.needed = traits.directNeedMin(forDay: iso)
        }
        read.performance = Dictionary(
            try await CoreRead.seriesChecked(.rest, from: first, to: iso, reader: reader, now: now).map { ($0.day, $0) },
            uniquingKeysWith: { $1 }
        )
        let stages = try await Self.stages(from: first, through: day.plusDays(-1), zone: zone, reader: reader)
        for kind in GooseNightStageKind.allCases {
            let nights = stages[kind] ?? []
            let week = nights.filter { $0.day >= day.plusDays(-7).description }
            read.usual[kind] = Usual(
                range: GooseBaselineStats.usualRange(nights, before: iso, leavingOut: leftOut),
                before: GooseBaselineStats.trailingMean(week.filter { !leftOut.contains($0.day) }.map(\.value), excludingNewest: false),
                earlier: Array(week.compactMap(\.value).suffix(6).reversed())
            )
        }
        if let night { read.recorded = try await CoreRead.sleepProvenanceChecked(iso, nightRef: night, reader: reader).provenance }
        read.naps = try await naps(of: day, zone: zone, reader: reader)
        return read
    }

    /// The naps that began on the day, from its 04:00 to the next.
    static func naps(of day: PkLocalDate, zone: PkZone, reader: StoreReader) async throws -> [CoreRead.Nap] {
        let window = DoseDueSlots.logicalDayWindow(day, zone: zone)
        return try await CoreRead.napsChecked(from: Int(window.start), to: Int(window.end) - 1, reader: reader)
    }

    /// The minutes of each stage in the nights up to `day`, from the oldest to the newest.
    static func stages(from first: String, through day: PkLocalDate, zone: PkZone,
                       reader: StoreReader) async throws -> [GooseNightStageKind: [(day: String, value: Double?)]] {
        let series = try await SleepEditor.stageSeries(from: first, through: day, zone: zone, reader: reader)
        return [.deep: series["deep"] ?? [], .rem: series["rem"] ?? [], .light: series["light"] ?? [], .awake: series["awake"] ?? []]
    }
}

extension GooseNightStageKind {
    /// The order of the page's list, the same every day.
    static let listed: [GooseNightStageKind] = [.deep, .rem, .light, .awake]

    /// Its history on `MetricHistoryScreen`. Nothing for the time awake, which has no history of its own.
    var historyKey: String? {
        switch self {
        case .deep: "sleep_deep_min"
        case .rem: "sleep_rem_min"
        case .light: "sleep_light_min"
        case .awake: nil
        }
    }

    /// The scale is the same every night, in minutes, so places can be compared. The same numbers stand in `SleepWords` of Android.
    func track(band: GooseTrack.Band? = nil, marker: Double? = nil, earlier: [Double] = []) -> GooseTrack {
        let ends: (low: Double, high: Double) = switch self {
        case .deep: (0, 150)
        case .rem: (0, 200)
        case .light: (100, 360)
        case .awake: (0, 120)
        }
        return GooseTrack(scaleLow: ends.low, scaleHigh: ends.high, band: band, marker: marker, earlier: earlier)
    }
}

/// Which of the formatter's words belongs to what the core answered about a night. No number is made here.
enum SleepWords {
    /// The plot has ten hours, and more when a night was longer.
    static let plotMinutes: Double = 600

    static func isOpen(_ bundle: GooseSnapshotBundle) -> Bool { bundle.night?.settled == false || bundle.nightPair?.night?.settled == false }

    static func hasFailed(_ bundle: GooseSnapshotBundle) -> Bool { bundle.night?.readFailed == true || bundle.nightPair?.failed == true }

    // MARK: The figure

    /// The time asleep. What an open night has so far can still change, so it has none.
    static func asleep(_ bundle: GooseSnapshotBundle) -> GooseShown {
        if hasFailed(bundle) { return .missing(.notLoaded) }
        if isOpen(bundle) { return .missing(.settling) }
        return bundle.today.metrics.sleepMinutes.map { .value(GooseFormatter.duration(minutes: $0)) } ?? .missing(missing(bundle))
    }

    /// Why the day has no night.
    static func missing(_ bundle: GooseSnapshotBundle) -> GooseMissing {
        guard let night = bundle.night, !hasFailed(bundle) else { return .notLoaded }
        if RecoveryWords.why(night.reason) == .notWorn { return .notWorn }
        if isOpen(bundle) { return .settling }
        if bundle.nightPair?.nightsRecorded == 0 { return .noNights }
        return .noSleep
    }

    static func performance(_ bundle: GooseSnapshotBundle) -> GooseShown {
        guard let scores = bundle.scores[bundle.today.dayIso] else { return .missing(.notLoaded) }
        if let rest = scores.rest { return .value(GooseFormatter.percent(rest.value)) }
        return .missing(scores.isBeingWorkedOut || bundle.night?.rebuilding == true ? .beingWorkedOut : .notMeasured)
    }

    /// The newest sleep performance before this day, with its own date.
    static func lastPerformance(_ bundle: GooseSnapshotBundle) -> (day: PkLocalDate, score: Double)? {
        guard let iso = bundle.scores.filter({ $0.key < bundle.today.dayIso && $0.value.rest != nil }).keys.max(),
              let rest = bundle.scores[iso]?.rest, let day = PkLocalDate(iso: iso) else { return nil }
        return (day, rest.value)
    }

    // MARK: The nights

    /// The time asleep of the nights of the last `count` days, in minutes.
    private static func lane(_ bundle: GooseSnapshotBundle, last count: Int) -> (first: PkLocalDate, values: [Float])? {
        guard let lane = bundle.trends.lanes(days: GooseLiveInputs.journalDays).first(where: { $0.lane == .sleep }),
              let start = PkLocalDate(iso: lane.startDayIso) else { return nil }
        let values = lane.values.values.suffix(count)
        return (start.plusDays(Int64(lane.values.values.count - values.count)), Array(values))
    }

    /// The finite positive daily sleep target stored for the selected night itself (`nil` on failed, open, missing,
    /// cold-start, or carried/stale nights so an unsupported carried value is never shown as measured).
    static func needed(_ bundle: GooseSnapshotBundle, read: RecoveryRead<SleepNightRead> = .loading) -> Double? {
        guard !hasFailed(bundle), !isOpen(bundle), !read.hasFailed else { return nil }
        let hasSelectedSleep: Bool = {
            if let minutes = bundle.today.metrics.sleepMinutes, minutes.isFinite, minutes > 0 { return true }
            if case .done(let nightRead) = read,
               let point = nightRead.asleep[bundle.today.dayIso], !point.isOpen, point.value.isFinite, point.value > 0 {
                return true
            }
            return false
        }()
        guard hasSelectedSleep else { return nil }
        if case .done(let nightRead) = read {
            return nightRead.needed.flatMap { $0.isFinite && $0 > 0 ? $0 : nil }
        }
        guard bundle.today.metrics.provenance?[GooseLiveInputs.carriedSleepNeedKey] == nil,
              let minutes = bundle.today.metrics.sleepNeedMinutes, minutes.isFinite, minutes > 0
        else { return nil }
        return minutes
    }

    /// The columns and the line of what the night needed, on one scale.
    static func nights(_ bundle: GooseSnapshotBundle, read: RecoveryRead<SleepNightRead> = .loading,
                       count: Int) -> (columns: [GooseNight], guides: [GooseGuide]) {
        guard count > 0 else { return ([], []) }
        let selectedMinutes = isOpen(bundle) || hasFailed(bundle) ? 0 :
            (bundle.today.metrics.sleepMinutes.flatMap { $0.isFinite && $0 > 0 ? $0 : nil } ?? 0)
        // The selected column and supporting figure share the bundle's night. A previous night cannot supply its guide.
        let need = selectedMinutes > 0 ? Self.needed(bundle, read: read) : nil
        func scale(pastMax: Double) -> (top: Double, guides: [GooseGuide]) {
            let top = max(plotMinutes, pastMax, selectedMinutes, need ?? 0)
            let guides = need.map { [GooseGuide(at: $0 / top, label: GooseFormatter.need(minutes: $0))] } ?? []
            return (top, guides)
        }

        if case .done(let nightRead) = read, let anchor = PkLocalDate(iso: bundle.today.dayIso) {
            let days = (0..<count).reversed().map { anchor.plusDays(-Int64($0)) }
            let pastMax = days.dropLast().compactMap { day -> Double? in
                guard let point = nightRead.asleep[day.description], !point.isOpen, point.value.isFinite, point.value > 0 else { return nil }
                return point.value
            }.max() ?? 0
            let (top, guides) = scale(pastMax: pastMax)
            let columns = days.enumerated().map { index, day -> GooseNight in
                if index == days.count - 1 {
                    return GooseNight(day: day, shown: asleep(bundle), height: selectedMinutes / top)
                }
                let iso = day.description
                if let point = nightRead.asleep[iso], !point.isOpen, point.value.isFinite, point.value > 0 {
                    return GooseNight(day: day, shown: .value(GooseFormatter.duration(minutes: point.value)), height: point.value / top)
                }
                let rebuilding = nightRead.performance[iso]?.isBeingWorkedOut == true
                    || nightRead.asleep[iso]?.isBeingWorkedOut == true
                    || missing(on: day, bundle) == .beingWorkedOut
                return GooseNight(day: day, shown: .missing(rebuilding ? .beingWorkedOut : .noSleep), height: 0)
            }
            return (columns, guides)
        }
        guard let shown = lane(bundle, last: count), !shown.values.isEmpty else { return ([], []) }
        let pastMax = shown.values.dropLast().filter { $0.isFinite && $0 > 0 }.max().map(Double.init) ?? 0
        let (top, guides) = scale(pastMax: pastMax)
        let columns = shown.values.enumerated().map { index, value -> GooseNight in
            let day = shown.first.plusDays(Int64(index))
            // The column of the page's day is the figure over it.
            if index == shown.values.count - 1 {
                return GooseNight(day: day, shown: asleep(bundle), height: selectedMinutes / top)
            }
            guard value.isFinite, value > 0 else { return GooseNight(day: day, shown: .missing(missing(on: day, bundle)), height: 0) }
            return GooseNight(day: day, shown: .value(GooseFormatter.duration(minutes: Double(value))), height: Double(value) / top)
        }
        return (columns, guides)
    }

    private static func missing(on day: PkLocalDate, _ bundle: GooseSnapshotBundle) -> GooseMissing {
        bundle.scores[day.description]?.isBeingWorkedOut == true ? .beingWorkedOut : .noSleep
    }

    /// `7 nights scored, average 6h 59m`, and what the average leaves out. The average is the core's (`MeanStretch`). When the nights are of
    /// two kinds it is of those Goose scored, and the others are counted.
    static func summary(_ bundle: GooseSnapshotBundle, read: RecoveryRead<SleepNightRead> = .loading, count: Int) -> [String] {
        if read.hasFailed { return [GooseMissing.notLoaded.text] }
        if case .done(let nightRead) = read, let anchor = PkLocalDate(iso: bundle.today.dayIso) {
            let days = (0..<count).reversed().map { anchor.plusDays(-Int64($0)) }
            let closed: [(iso: String, minutes: Double)] = days.enumerated().compactMap { index, day in
                let iso = day.description
                if index == days.count - 1 {
                    guard !isOpen(bundle), let minutes = bundle.today.metrics.sleepMinutes, minutes.isFinite, minutes > 0 else { return nil }
                    return (iso, minutes)
                }
                guard let point = nightRead.asleep[iso], !point.isOpen, point.value.isFinite else { return nil }
                return (iso, point.value)
            }
            let compared = closed.filter { !nightRead.leftOut.contains($0.iso) }
            var own: [Double] = [], imported: [Double] = []
            for entry in compared {
                let source = nightRead.performance[entry.iso]?.source ?? bundle.scores[entry.iso]?.rest?.source
                if source == .imported { imported.append(entry.minutes) } else { own.append(entry.minutes) }
            }
            let isMixed = !own.isEmpty && !imported.isEmpty, averaged = isMixed ? own : own + imported
            let stretch = MeanStretch(days: count)
            var lines: [String] = []
            if let mean = stretch.mean(averaged) {
                lines.append(GooseFormatter.nights(scored: averaged.count, average: GooseFormatter.duration(minutes: mean),
                                                   imported: isMixed ? imported.count : 0))
            } else {
                lines.append(GooseMissing.tooFewNights(have: averaged.count, need: stretch.daysNeeded).text)
            }
            let leftOut = closed.count - compared.count
            if let words = GooseFormatter.restOrSickLeftOut(leftOut) { lines.append(words) }
            return lines
        }
        guard bundle.trends.daysLeftOut != nil, let span = lane(bundle, last: count) else { return [GooseMissing.notLoaded.text] }
        var values = span.values
        if isOpen(bundle), !values.isEmpty { values[values.count - 1] = .nan }
        let compared = bundle.trends.compared(values, from: span.first.description)
        var own: [Double] = [], imported: [Double] = []
        for (index, value) in compared.enumerated() where value.isFinite {
            let iso = span.first.plusDays(Int64(index)).description
            if bundle.scores[iso]?.rest?.source == .imported { imported.append(Double(value)) } else { own.append(Double(value)) }
        }
        let isMixed = !own.isEmpty && !imported.isEmpty, averaged = isMixed ? own : own + imported
        let stretch = MeanStretch(days: count)
        var lines: [String] = []
        if let mean = stretch.mean(averaged) {
            lines.append(GooseFormatter.nights(scored: averaged.count, average: GooseFormatter.duration(minutes: mean), imported: isMixed ? imported.count : 0))
        } else {
            lines.append(GooseMissing.tooFewNights(have: averaged.count, need: stretch.daysNeeded).text)
        }
        let leftOut = zip(values, compared).filter { $0.isFinite && !$1.isFinite }.count
        if let words = GooseFormatter.restOrSickLeftOut(leftOut) { lines.append(words) }
        return lines
    }

    // MARK: The stages

    /// One stage as its row shows it.
    struct Stage {
        let kind: GooseNightStageKind
        let shown: GooseShown
        let track: GooseTrack
        let share: String?
        let note: String
    }

    /// The stages of the night, whose minutes add up to the time in bed with what has none. `read` is nothing while it is on its way.
    static func stages(_ bundle: GooseSnapshotBundle, read: RecoveryRead<SleepNightRead>) -> [Stage] {
        let night = bundle.nightPair?.night, figures = bundle.nightPair?.figures
        let minutes: [Double?] = [figures?.deepMinutes, figures?.remMinutes, figures?.lightMinutes, figures?.awakeMinutes]
        let inBed = night.map { Double($0.endTs - $0.startTs) / 60 }
        // With all of them the parts are rounded together, and the last one is the time without a stage.
        let whole = minutes.contains { $0 == nil } ? nil : GooseFormatter.minutesOfWhole(
            seconds: (minutes.compactMap { $0 } + [night?.unstagedMinutes ?? 0]).map { Int(($0 * 60).rounded()) })
        let missing: GooseMissing = isOpen(bundle) ? .settling : figures == nil ? Self.missing(bundle) : .notMeasured
        return GooseNightStageKind.listed.enumerated().map { index, kind in
            guard let value = minutes[index], !isOpen(bundle), !hasFailed(bundle) else {
                return Stage(kind: kind, shown: .missing(hasFailed(bundle) ? .notLoaded : missing), track: kind.track(), share: nil, note: "")
            }
            let usual = read.answer?.usual[kind]
            var band: GooseTrack.Band?
            if case .range(let low, let high, _)? = usual?.range { band = GooseTrack.Band(low: max(0, low), high: high) }
            let words = switch read {
            case .loading: ""
            case .notLoaded: GooseMissing.notLoaded.text
            case .done: self.usual(usual, value: value)
            }
            return Stage(kind: kind, shown: .value(whole?[index] ?? GooseFormatter.duration(minutes: value)),
                         track: kind.track(band: band, marker: value, earlier: usual?.earlier ?? []),
                         share: GooseFormatter.stageShare(minutes: value, ofNight: inBed), note: words)
        }
    }

    /// `Usual 1h 8m to 1h 31m. +6 min vs 7 days`
    private static func usual(_ usual: SleepNightRead.Usual?, value: Double) -> String {
        guard let usual else { return GooseMissing.notLoaded.text }
        switch usual.range {
        case .range(let low, let high, _):
            return GooseFormatter.usual(GooseFormatter.lengthRange(low: max(0, low), high: high),
                                        difference: usual.before.map { GooseFormatter.lengthDifference(minutes: value - $0, against: "7 days") })
        case .tooFew(let nights, let needed): return GooseMissing.tooFewNights(have: nights, need: needed).text
        }
    }

    // MARK: The night before

    /// One figure of both nights.
    struct Compared: Identifiable {
        let name: String
        let before: GooseShown
        /// `This night 7h 40m, +28 min`, or why this night has no such figure.
        let line: String?
        var id: String { name }
    }

    /// Why the night cannot be compared. Only the night of the calendar day before counts, never an older one.
    static func whyNotCompared(_ bundle: GooseSnapshotBundle) -> String? {
        if hasFailed(bundle) { return GooseMissing.notLoaded.text }
        if isOpen(bundle) { return GooseMissing.settling.text }
        guard let pair = bundle.nightPair, pair.figures != nil else { return missing(bundle).text }
        return pair.figuresBefore == nil ? GooseFormatter.noNightBefore(nights: pair.nightsRecorded, control: "Compare") : nil
    }

    static func compared(_ bundle: GooseSnapshotBundle, read: SleepNightRead?) -> [Compared] {
        guard whyNotCompared(bundle) == nil, let now = bundle.nightPair?.figures, let before = bundle.nightPair?.figuresBefore else { return [] }
        func row(_ name: String, _ from: Double?, _ to: Double?, why: GooseMissing? = nil, _ words: (Double) -> GooseReadout,
                 _ change: (Double, Double) -> GooseReadout) -> Compared {
            var line: String?
            if let from, let to { line = GooseFormatter.thisNight(words(to), change: change(from, to)) }
            if to == nil, let why { line = GooseFormatter.thisNightHasNone(why) }
            return Compared(name: name, before: from.map { .value(words($0)) } ?? .missing(.notMeasured), line: line)
        }
        func length(_ name: String, _ from: Double?, _ to: Double?) -> Compared {
            row(name, from, to, { GooseFormatter.duration(minutes: $0) }, { GooseFormatter.lengthChange(from: $0, to: $1) })
        }
        func rate(_ name: String, _ from: Double?, _ to: Double?, why: GooseMissing?) -> Compared {
            row(name, from, to, why: why, { GooseFormatter.heartRate(bpm: $0) }, { GooseFormatter.change(from: $0, to: $1, unit: "bpm") })
        }
        return [
            length("Time asleep", before.asleepMinutes, now.asleepMinutes),
            length(GooseNightStageKind.deep.text, before.deepMinutes, now.deepMinutes),
            length(GooseNightStageKind.rem.text, before.remMinutes, now.remMinutes),
            length(GooseNightStageKind.light.text, before.lightMinutes, now.lightMinutes),
            rate("Resting heart rate", before.restingHr.map(Double.init), now.restingHr.map(Double.init), why: why(read?.restingHeartRate)),
            row("HRV", before.hrv, now.hrv, why: why(read?.hrv), { GooseFormatter.hrv(ms: $0) }, { GooseFormatter.change(from: $0, to: $1, unit: "ms") }),
            rate("Lowest heart rate", before.lowestHeartRate?.bpm, now.lowestHeartRate?.bpm,
                 why: now.hasHours ? .notEnoughHeartRate : nil),
        ]
    }

    /// The core's own reason for a figure of this night that is missing.
    private static func why(_ reading: CoreRead.NightReading?) -> GooseMissing? {
        switch reading?.missing {
        case .tooFewCleanBeats, .beatsCountedTwice: .tooFewCleanBeats
        case .tooFewReadings, .noReadings: .notEnoughHeartRate
        case .tooLittleOfTheSession, .tooFewHours, nil: nil
        }
    }

    // MARK: Where it is from

    /// Whose night it is. A night that the user added or changed says so.
    static func source(_ bundle: GooseSnapshotBundle) -> String? {
        let night = bundle.nightPair?.night
        guard let source = bundle.nightPair?.figures?.source ?? night?.source ?? night?.nightRef?.originKind else { return nil }
        if source == "manual" { return "Added by you" }
        if night?.edited == true { return GooseFormatter.source(.edited) }
        if let watch = watchSource(night?.nightRef?.ownerId) ?? watchSource(bundle.nightPair?.figures?.source) ?? watchSource(night?.source) {
            return GooseFormatter.source(watch)
        }
        return GooseFormatter.source(source == "healthImport" ? .whoopImport : .strap)
    }

    private static func watchSource(_ raw: String?) -> GooseValueSource? {
        switch raw?.lowercased() {
        case "apple-health", "apple_health": .appleHealth
        case "health-connect", "health_connect": .healthConnect
        default: nil
        }
    }
}
