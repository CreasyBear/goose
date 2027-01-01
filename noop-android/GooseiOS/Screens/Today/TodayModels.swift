import GooseAppState
import GooseBiohack
import func GooseCore.stress
import Observation
import StrandAnalytics
import StrandCore
import SwiftUI
import WhoopStore

// What Today shows, as data. The numbers are the core's. The words are `GooseFormatter`'s. The page only puts them in their slots.
// The Android twin is `U/today/TodayModels.kt`: same names, same order, same answers.

/// The ends of the range track of each measurement. They stay the same from day to day, so that two days can be compared by eye.
enum TodayScale {
    /// Minutes asleep.
    static let sleep = 240.0...600.0
    static let strain = 0.0...21.0
    /// Milliseconds.
    static let hrv = 50.0...120.0
    /// Milligrams at bedtime.
    static let caffeineAtBed = 0.0...150.0

    static func track(_ scale: ClosedRange<Double>, marker: Double?, band: ClosedRange<Double>? = nil, tone: GooseTone = .none) -> GooseTrack {
        GooseTrack(scaleLow: scale.lowerBound, scaleHigh: scale.upperBound,
                   band: band.map { .init(low: $0.lowerBound, high: $0.upperBound) }, marker: marker, tone: tone)
    }
}

/// One row under the dial.
struct TodayMetric: Identifiable, Equatable {
    enum Kind: String, CaseIterable { case sleep, strain, hrv, caffeineAtBed }

    let kind: Kind
    let shown: GooseShown
    var note: String?
    var noteTone: GooseTone = .none
    let track: GooseTrack
    /// The mark of the compound whose level it is. The track has its colour.
    var compound: GooseMark?

    var id: Kind { kind }

    var name: String {
        switch kind {
        case .sleep: "Sleep"
        case .strain: "Strain"
        case .hrv: "HRV"
        case .caffeineAtBed: "Caffeine at bed"
        }
    }

    /// Sleep and strain have a colour of their own.
    var domain: GooseColorRole? {
        switch kind {
        case .sleep: .sleep
        case .strain: .strain
        case .hrv, .caffeineAtBed: nil
        }
    }
}

/// The four rows, Recovery on the dial, and why any of them is missing.
enum TodayMetrics {
    /// `bundle` is nothing while the day loads, and when it `failed` to.
    static func rows(_ bundle: GooseSnapshotBundle?, isToday: Bool, failed: Bool = false, isPaired: Bool = true) -> [TodayMetric] {
        guard let bundle else {
            let shown: GooseShown = failed ? .missing(.notLoaded) : .loading
            return TodayMetric.Kind.allCases.map { TodayMetric(kind: $0, shown: shown, track: TodayScale.track(scale($0), marker: nil)) }
        }
        return [sleep(bundle, isToday: isToday), strain(bundle, isPaired: isPaired), hrv(bundle, isToday: isToday), caffeineAtBed(bundle)]
    }

    private static func scale(_ kind: TodayMetric.Kind) -> ClosedRange<Double> {
        switch kind {
        case .sleep: TodayScale.sleep
        case .strain: TodayScale.strain
        case .hrv: TodayScale.hrv
        case .caffeineAtBed: TodayScale.caffeineAtBed
        }
    }

    private static func sleep(_ bundle: GooseSnapshotBundle, isToday: Bool) -> TodayMetric {
        let minutes = known(bundle.today.metrics.sleepMinutes, above: 0)
        let note = isOpen(bundle, isToday: isToday) ? GooseMissing.settling.text
            : bundle.nightPair?.night?.efficiency.map { GooseFormatter.efficient(percent: $0 * 100) }
        return TodayMetric(kind: .sleep, shown: minutes.map { .value(GooseFormatter.duration(minutes: $0)) } ?? .missing(whyNoNight(bundle, isToday: isToday)),
                           note: note, track: TodayScale.track(TodayScale.sleep, marker: minutes, band: usual(bundle) { $0.sleepMinutes }))
    }

    private static func strain(_ bundle: GooseSnapshotBundle, isPaired: Bool) -> TodayMetric {
        let strain = known(bundle.today.metrics.dayStrain)
        return TodayMetric(kind: .strain, shown: strain.map { .value(GooseFormatter.strain($0)) } ?? .missing(whyNoStrain(bundle, isPaired: isPaired)),
                           note: against(strain, in: bundle, decimals: 1, tooFew: { .tooFewDays(have: $0, need: $1) }) { $0.dayStrain },
                           track: TodayScale.track(TodayScale.strain, marker: strain))
    }

    private static func hrv(_ bundle: GooseSnapshotBundle, isToday: Bool) -> TodayMetric {
        let ms = known(bundle.today.metrics.hrvMs, above: 0)
        let note = isOpen(bundle, isToday: isToday) ? GooseMissing.settling.text : against(ms, in: bundle, decimals: 0) { $0.hrvMs }
        return TodayMetric(kind: .hrv, shown: ms.map { .value(GooseFormatter.hrv(ms: $0)) } ?? .missing(whyNoNight(bundle, isToday: isToday, needsBeats: true)),
                           note: note, track: TodayScale.track(TodayScale.hrv, marker: ms, band: usual(bundle) { $0.hrvMs }, tone: .good))
    }

    /// The core's one answer (`TodaySnapshot.Caffeine.atBedtimeMg`): what is left at the day's bedtime, meals and own half-life
    /// counted. The Journal and the dial read the same field.
    private static func caffeineAtBed(_ bundle: GooseSnapshotBundle) -> TodayMetric {
        let caffeine = bundle.today.caffeine, limit = JournalLevels.limit(PkCompoundCatalog.caffeine.id, in: bundle)
        let band = limit.map { TodayScale.caffeineAtBed.lowerBound...$0 }, mark = RecoveryBoard.mark(PkCompoundCatalog.caffeine.id, bundle)
        guard caffeine.atBedtimeMg.isFinite, caffeine.atBedtimeMg > 0 || caffeine.activeNowMg > 0 else {
            return TodayMetric(kind: .caffeineAtBed, shown: .missing(caffeine.atBedtimeMg.isFinite ? .notLogged : .notLoaded),
                               track: TodayScale.track(TodayScale.caffeineAtBed, marker: nil, band: band), compound: mark)
        }
        let isAbove = limit.map { caffeine.atBedtimeMg > $0 } ?? false
        // A level that some doses are missing from says so before anything else.
        let leftOut = JournalPage.onBoard(bundle).first { JournalPage.canonical($0.compoundId) == PkCompoundCatalog.caffeine.id }?.dosesLeftOut
        return TodayMetric(kind: .caffeineAtBed, shown: .value(GooseFormatter.level(caffeine.atBedtimeMg, unit: .mg)),
                           note: leftOut?.text ?? limit.map { GooseFormatter.againstLimit(GooseFormatter.amount($0, unit: .mg), isAbove: isAbove) },
                           noteTone: isAbove || leftOut != nil ? .middle : .none,
                           track: TodayScale.track(TodayScale.caffeineAtBed, marker: caffeine.atBedtimeMg, band: band), compound: mark)
    }

    // MARK: Recovery

    /// The score, or why there is none, as Recovery itself says it.
    static func recovery(_ bundle: GooseSnapshotBundle) -> GooseShown { RecoveryWords.score(bundle) }

    /// The core's band of the score. Without a score, what the dash stands for.
    static func band(_ bundle: GooseSnapshotBundle) -> GooseDialBand {
        bundle.today.metrics.recoveryPct.map { score -> GooseDialBand in
            switch RecoveryScorer.band(score) {
            case "green": .high
            case "yellow": .middle
            default: .low
            }
        } ?? .words("Recovery")
    }

    static func comparison(_ bundle: GooseSnapshotBundle) -> String? {
        against(bundle.today.metrics.recoveryPct, in: bundle, decimals: 0) { $0.recoveryPct }
    }

    /// The newest finished score, while last night still arrives. It has its own date, so it is never read as this morning's.
    static func lastScore(_ bundle: GooseSnapshotBundle, isToday: Bool) -> (day: PkLocalDate, score: Double)? {
        isOpen(bundle, isToday: isToday) && bundle.today.metrics.recoveryPct == nil ? RecoveryWords.lastScore(bundle) : nil
    }

    // MARK: Why nothing is there

    /// Last night is still arriving, so nothing read from it is final.
    static func isOpen(_ bundle: GooseSnapshotBundle, isToday: Bool) -> Bool { isToday && bundle.night?.settled == false }

    /// Which reason comes first is the skill's order: not worn, settling, being worked out, then what the night itself lacks.
    /// `needsBeats`: HRV.
    static func whyNoNight(_ bundle: GooseSnapshotBundle, isToday: Bool, needsBeats: Bool = false) -> GooseMissing {
        let night = bundle.night, reason = night?.reason
        if night?.readFailed == true || bundle.nightPair?.failed == true { return .notLoaded }
        if RecoveryWords.why(reason) == .notWorn { return .notWorn }
        if isOpen(bundle, isToday: isToday) || RecoveryWords.why(reason) == .settling { return .settling }
        if night?.rebuilding == true || bundle.scores[bundle.today.dayIso]?.isBeingWorkedOut == true { return .beingWorkedOut }
        if bundle.nightPair?.nightsRecorded == 0 { return .noNights }
        if RecoveryWords.why(reason) == .noSleep || known(bundle.today.metrics.sleepMinutes, above: 0) == nil { return .noSleep }
        if needsBeats, let why = RecoveryWords.why(reason), why == .tooFewCleanBeats || why == .notEnoughHeartRate || why == .watchOnly { return why }
        return .notMeasured
    }

    private static func whyNoStrain(_ bundle: GooseSnapshotBundle, isPaired: Bool) -> GooseMissing {
        if bundle.night?.readFailed == true { return .notLoaded }
        if bundle.night?.rebuilding == true || bundle.scores[bundle.today.dayIso]?.isBeingWorkedOut == true { return .beingWorkedOut }
        if !isPaired, bundle.nightPair?.nightsRecorded == 0 { return .noStrap }
        switch bundle.night?.effortRefusal {
        case .noHeartRate, .tooFewReadings, .noCreditedTime: return .notEnoughHeartRate
        case .noMaximumHeartRate, .noRestingHeartRate, .invalidReserve: return .notMeasured
        case nil: return .notEnoughHeartRate
        }
    }

    // MARK: Against the days before

    /// `+12 vs 7 days`: against the average of the seven days before this one. This day is not in it, and neither are rest and sick
    /// days, or a day that is not over. The average and how many days it needs are the core's (`GooseBaselineStats.trailingMean`).
    static func against(_ value: Double?, in bundle: GooseSnapshotBundle, decimals: Int,
                        tooFew: (Int, Int) -> GooseMissing = { .tooFewNights(have: $0, need: $1) },
                        of reading: (TrendsInputs.Day) -> Double?) -> String? {
        guard let value, let day = PkLocalDate(iso: bundle.today.dayIso) else { return nil }
        let against = "7 days"
        guard let leftOut = bundle.baselineExcludedDays else { return GooseFormatter.comparisonNotLoaded(against: "vs \(against)") }
        let first = day.plusDays(-7).description, last = day.description
        let before = bundle.inputs.trends.days.filter { $0.dayIso >= first && $0.dayIso < last && !leftOut.contains($0.dayIso) }
            .compactMap { known(reading($0.finished)) }
        guard let mean = GooseBaselineStats.trailingMean(before.map(Optional.some), excludingNewest: false) else {
            return tooFew(before.count, MeanStretch(days: 7).daysNeeded).text
        }
        return GooseFormatter.difference(value - mean, decimals: decimals, against: against).text
    }

    /// The core's usual range, from the nights before this one. None below four.
    static func usual(_ bundle: GooseSnapshotBundle, of reading: (TrendsInputs.Day) -> Double?) -> ClosedRange<Double>? {
        guard let leftOut = bundle.baselineExcludedDays,
              case .range(let low, let high, _) = GooseBaselineStats.usualRange(
                  bundle.inputs.trends.days.map { (day: $0.dayIso, value: reading($0.finished)) }, before: bundle.today.dayIso, leavingOut: leftOut),
              low <= high else { return nil }
        return low...high
    }

    private static func known(_ value: Double?, above least: Double? = nil) -> Double? {
        guard let value, value.isFinite, value > least ?? -.infinity else { return nil }
        return value
    }
}

/// What stands on the dial.
enum TodayDialModel {
    /// The compound of the inner ring. `chosen` is the user's. By itself it is the one with the largest share of its limit at bed.
    static func compound(_ levels: JournalLevels, in bundle: GooseSnapshotBundle, chosen: String?, isToday: Bool) -> (id: String, ring: GooseDialCompound)? {
        let bed = bundle.today.bedtimeEpochSec
        func shareAtBed(_ level: JournalLevels.Level) -> Double {
            guard let limit = level.limit, limit > 0 else { return 0 }
            return (GooseLevelMath.level(level.curve.points, at: bed) ?? 0) / limit
        }
        let own = levels.all.filter { $0.limit != nil && ring($0, in: bundle, isToday: isToday) != nil }.max { shareAtBed($0) < shareAtBed($1) }
        guard let level = chosen.flatMap({ levels[$0] }) ?? own, let ring = ring(level, in: bundle, isToday: isToday) else { return nil }
        return (level.id, ring)
    }

    /// From the dose until the curve falls below its limit, both read off the core's curve. Without a limit: until it is under 1% of the
    /// day's highest.
    private static func ring(_ level: JournalLevels.Level, in bundle: GooseSnapshotBundle, isToday: Bool) -> GooseDialCompound? {
        let points = level.curve.points, least = level.limit ?? GooseLevelMath.highest(points) / 100
        guard least > 0, let last = points.lastIndex(where: { ($0.level ?? 0) >= least }) else { return nil }
        let first = points[...last].lastIndex { ($0.level ?? 0) < least }.map { $0 + 1 } ?? points.startIndex
        let dose = bundle.today.doseMarks.last { JournalPage.canonical($0.compoundId) == level.id && $0.takenAtEpochSec <= points[first].at }
        return GooseDialCompound(mark: level.curve.mark, name: level.curve.name, from: dose?.takenAtEpochSec ?? points[first].at,
                                 until: points[last].at, estimatedFrom: isToday ? bundle.today.nowEpochSec : nil)
    }

    /// Every dose that was taken that day, at its own moment.
    static func doses(_ bundle: GooseSnapshotBundle) -> [GooseDialDose] {
        let zone = bundle.inputs.today.zone.pkZone, customs = bundle.inputs.today.customCompounds
        return bundle.today.doseMarks.map { mark in
            let id = JournalPage.canonical(mark.compoundId), name = GooseSnapshotStore.compoundName(id, customs: customs)
            let dose = bundle.inputs.today.doses.first { $0.takenAtEpochSec == mark.takenAtEpochSec && JournalPage.canonical($0.compoundId) == id }
            let amount = dose.map { GooseFormatter.amount($0.doseUnknown == true ? nil : $0.amount, unit: $0.unit) }
            // Read aloud only, one after the other: what, then when.
            let spoken = [amount.map { GooseFormatter.dose($0, compound: name) } ?? name,
                          GooseFormatter.doseTime(mark.takenAtEpochSec, zone: zone, loggedOffsetSec: dose?.utcOffsetSeconds)]
            return GooseDialDose(at: mark.takenAtEpochSec, mark: RecoveryBoard.mark(id, bundle), spoken: spoken.joined(separator: ", "))
        }
    }

    /// What a finger on the dial reads: the heart rate, then the compound on the ring.
    static func read(_ moment: Int64, in bundle: GooseSnapshotBundle, levels: JournalLevels, compound: String?) -> [(name: String, shown: GooseShown)] {
        var out: [(name: String, shown: GooseShown)] = []
        if let bpm = heartRate(at: moment, in: bundle.spacetime) { out.append((name: "Heart rate", shown: .value(GooseFormatter.heartRate(bpm: bpm)))) }
        if let compound, let name = levels[compound]?.curve.name, let level = levels.shown(compound, at: moment) {
            out.append((name: name, shown: .value(level)))
        }
        return out
    }

    /// The length of one heart-rate bucket, which is stamped with its start (`CoreRead.heartRate`).
    static let heartBucketSec: Int64 = 300

    /// The heart rate of the bucket a moment falls in, never a neighbour's across a gap.
    static func heartRate(at epochSec: Int64, in spacetime: GooseSpacetimeTelemetry?) -> Double? {
        guard let bucket = spacetime?.hrSamples.last(where: { $0.epochSec <= epochSec }),
              epochSec - bucket.epochSec < heartBucketSec, bucket.bpm.isFinite else { return nil }
        return bucket.bpm
    }

    /// What the goose says while its whisper stands. The twin decides how it is and which numbers go with that. A past day has only its
    /// Recovery and its HRV.
    @MainActor static func says(_ twin: GooseTwinHost, isCombo: Bool, isToday: Bool) -> String {
        guard isCombo, let plan = twin.plan, let signal = twin.signal else { return GooseFormatter.gooseSays(.honk) }
        let scores = GooseSays.other(recovery: signal.chargePct, hrvMs: signal.hrvRmssdMs)
        guard isToday else { return GooseFormatter.gooseSays(scores) }
        if signal.wearStatus == .offWrist { return GooseFormatter.gooseSays(.notWorn) }
        let what: GooseSays = switch plan.state {
        case .offWrist: .notWorn
        case .z4Z5Sprint: .runningHard(bpm: signal.liveBpm.map(Double.init), strain: signal.dayStrain)
        case .batemanWiredEye, .caffeinePeak:
            .fullOfCaffeine(caffeine: signal.caffeineActiveNowMg > 0 ? GooseFormatter.level(signal.caffeineActiveNowMg, unit: .mg) : nil)
        case .sleepLoaf: .asleep(minutes: signal.sleepMinutes, restingBpm: signal.restingHrBpm.map(Double.init))
        case .postMealPeckGulp: .fed(kcal: signal.lastMealKcal.map(Double.init))
        case .breathworkFloat: .breathingSlowly(hrvMs: signal.hrvRmssdMs)
        case .idlePerch, .sailingRegatta: scores
        }
        return GooseFormatter.gooseSays(what)
    }

    /// The goose's mood in the row under the Pond.
    static func mood(_ state: TwinStateId?) -> String {
        switch state {
        case .offWrist: "not worn"
        case .z4Z5Sprint: "running hard"
        case .breathworkFloat: "breathing slowly"
        case .sailingRegatta: "sailing"
        case .batemanWiredEye, .caffeinePeak: "wide awake"
        case .sleepLoaf: "asleep"
        case .postMealPeckGulp: "well fed"
        case .idlePerch, nil: "resting"
        }
    }
}

/// The compounds on board and the plot over them.
struct TodayOnBoard {
    struct Row: Identifiable {
        let id: String
        let name: String
        let mark: GooseMark
        let shown: GooseShown
        var detail: String?
    }

    /// How many rows stand before "Show 6 more".
    static let first = 8

    let rows: [Row]
    let curves: [GooseLevelCurve]
    /// What is on board and not on the plot, in the core's order. Each has its row below.
    let others: [String]
    /// The compounds that are almost gone, in one line.
    let almostGone: String?

    /// The core's one choice of curves for this moment. Journal asks for the same figure, so both pages draw the same ones.
    private static func levelChoice(_ bundle: GooseSnapshotBundle, figure: String?, isToday: Bool) -> GooseLevelChoice {
        let today = bundle.today
        return GooseLevelChoice(today.channels, windowStart: today.streamWindowStartEpochSec, windowEnd: today.streamWindowEndEpochSec,
                                moment: isToday ? today.nowEpochSec : nil, figure: figure ?? PkCompoundCatalog.caffeine.id)
    }

    /// Every compound with a curve that day, the drawn ones first.
    static func choice(_ bundle: GooseSnapshotBundle, figure: String?, isToday: Bool) -> [String] {
        let choice = levelChoice(bundle, figure: figure, isToday: isToday)
        return (choice.drawn + choice.notDrawn).map { JournalPage.canonical($0.compoundId) }
    }

    /// `figure` is the compound on the dial. The plot never leaves it out. `atBed` is the core's answer for the bedtime of a day that is
    /// over, and nothing while it is asked.
    init(_ bundle: GooseSnapshotBundle, levels: JournalLevels, figure: String?, isToday: Bool, atBed: GooseOnBoard?) {
        let today = bundle.today, zone = bundle.inputs.today.zone.pkZone, customs = bundle.inputs.today.customCompounds
        let choice = Self.levelChoice(bundle, figure: figure, isToday: isToday)
        curves = choice.drawn.compactMap { levels[$0.compoundId]?.curve }
        // The rows stand in the plot's order: the drawn ones first.
        let place = Dictionary((choice.drawn + choice.notDrawn).enumerated().map { (JournalPage.canonical($0.element.compoundId), $0.offset) },
                               uniquingKeysWith: min)
        // A level of alcohol rests on the weight, and says so when nobody gave one.
        func assumed(_ id: String) -> String? { id == PkCompoundCatalog.ethanol.id ? bundle.weightAssumed : nil }
        func inOrder(_ ids: [String]) -> [String] { ids.sorted { (place[$0] ?? .max, $0) < (place[$1] ?? .max, $1) } }
        func compoundName(_ id: String) -> String { GooseSnapshotStore.compoundName(id, customs: customs) }
        func row(_ id: String, _ shown: GooseShown, detail: String?) -> Row {
            Row(id: id, name: compoundName(id), mark: RecoveryBoard.mark(id, bundle), shown: shown, detail: detail)
        }
        if isToday {
            let items = Dictionary(JournalPage.onBoard(bundle).map { (JournalPage.canonical($0.compoundId), $0) }, uniquingKeysWith: { one, _ in one })
            rows = inOrder(Array(items.keys)).compactMap { id in
                items[id].map { row(id, .value(JournalPage.levelReadout($0, in: bundle)), detail: $0.dosesLeftOut?.text ?? assumed(id)) }
            }
            almostGone = GooseFormatter.almostGone(bundle.onBoardAnswer.almostGoneIds.map { compoundName(JournalPage.canonical($0)) })
        } else {
            let bed = today.bedtimeEpochSec
            rows = inOrder((atBed?.compoundIds ?? []).map(JournalPage.canonical)).map { id in
                row(id, levels.shown(id, at: bed).map { .value($0) } ?? .missing(.noCurve),
                    detail: atBed?.dosesLeftOut[id]?.text ?? assumed(id) ?? GooseFormatter.at(bed, zone: zone))
            }
            almostGone = GooseFormatter.almostGone((atBed?.almostGoneIds ?? []).map { compoundName(JournalPage.canonical($0)) })
        }
        let onBoard = Set(rows.map(\.id))
        others = choice.notDrawn.map { JournalPage.canonical($0.compoundId) }.filter(onBoard.contains).map(compoundName)
    }
}

/// The Doses row, the check-in and the question from it.
enum TodayLogged {
    /// `4 taken, next at 21:30`. While something is due it says that, so the page never reads as if nothing were left.
    static func doses(_ bundle: GooseSnapshotBundle) -> String {
        let today = bundle.today, due = today.dueCounts.due
        if due > 0 { return GooseFormatter.dosesDue(due) }
        let next = today.dueCheckIns.filter { $0.phase(nowEpochSec: today.nowEpochSec) == .comingUp }.map(\.scheduledEpochSec).min()
        let runs = bundle.inputs.today.schedules.contains { $0.active != false && ($0.endEpochSec.map { $0 > today.nowEpochSec } ?? true) }
        return GooseFormatter.dosesToday(taken: today.doseMarks.count, next: next.map { .at($0) } ?? (runs ? .none : .noSchedule),
                                         zone: bundle.inputs.today.zone.pkZone)
    }

    /// `4 taken, 1 missed`, by the core's calendar. Nothing on a day with no dose at all.
    static func doses(_ day: AdherenceCalendarDay) -> String? {
        GooseFormatter.dosesThatDay(taken: day.takenCount + day.unscheduledCount, skipped: day.skippedCount,
                                    missed: day.dueCount - day.takenCount - day.skippedCount - day.openCount)
    }

    /// The first question of the check-in that is not answered. One whose words name an hour waits for it, because an answer in the
    /// morning would be wrong. One about a target is left to the check-in, which knows whether there is one.
    static func question(_ items: [JournalCatalogItem], answers: [String: Bool], minuteOfDay: Int) -> JournalCatalogItem? {
        items.first { item in
            let words = item.displayName ?? item.canonical
            guard item.kind == .bool, answers[JournalRead.normalize(item.canonical)] == nil, !words.localizedCaseInsensitiveContains("target") else { return false }
            guard let hour = words.firstMatch(of: #/\b([01]\d|2[0-3]):([0-5]\d)\b/#), let at = Int(hour.1), let minute = Int(hour.2) else { return true }
            // The Goose day ends at 04:00, so 01:30 is late and not early.
            return (minuteOfDay < 4 * 60 ? minuteOfDay + 1_440 : minuteOfDay) >= at * 60 + minute
        }
    }
}

// MARK: - What the page asks for beside its day

/// The choice lives in the owner's scoped page settings. Observe a revision as
/// well as the value so an older read cannot win after two quick toggles.
@MainActor @Observable
final class StressBaselinePreference {
    static let shared = StressBaselinePreference()
    private let key = "goose.stressPersonalBaseline"
    private var revision: UInt64 = 0

    enum Choice: Equatable, Sendable {
        case sample
        case live(personal: Bool, revision: UInt64)

        var personal: Bool {
            if case .live(let personal, _) = self { return personal }
            return false
        }
    }

    func choice(activeSample: Bool, persisted: SampleVariant?, settings: @autoclosure () -> UserDefaults) -> Choice {
        guard !activeSample, persisted == nil else { return .sample }
        return .live(personal: settings().object(forKey: key) as? Bool ?? true, revision: revision)
    }

    fileprivate func toggle(_ choice: Choice, settings: @autoclosure () -> UserDefaults) {
        guard case .live(let personal, let version) = choice, version == revision else { return }
        settings().set(!personal, forKey: key)
        revision &+= 1
    }
}

/// Today, Stress and History capture the same source and scoring choice before
/// crossing an async boundary. A live day-relative reading is still live data.
struct StressReadID: Equatable, Sendable {
    let day: PkLocalDate
    let zone: String
    let generation: UInt64
    let session: UInt64
    let revision: Int
    let serial: Int
    let persistedVariant: SampleVariant?
    let choice: StressBaselinePreference.Choice
    var sample: Bool { choice == .sample }

    /// A cancelled view task or a changed source must never replace a newer answer.
    @MainActor
    func perform<Value>(in model: GooseAppModel, read: @MainActor () async -> Value,
                        publish: (Value) -> Void) async {
        guard !Task.isCancelled, self == model.stressReadID else { return }
        let answer = await read()
        guard !Task.isCancelled, self == model.stressReadID else { return }
        publish(answer)
    }

    func output(reader: StoreReader, now: Date) async throws -> CoreStress.Output {
        let query = DayQuery(reader: reader, day: day.description, now: now, sample: sample)
        return try await GooseCore.stress(StressQuery(day: query, personalBaseline: choice.personal)).output
    }
}

extension GooseAppModel {
    var stressReadID: StressReadID? {
        guard !isSwitchingSample, let bundle = selectedRead.bundle else { return nil }
        let variant = bundle.persistedSampleVariant
        let choice = StressBaselinePreference.shared.choice(activeSample: inSample, persisted: variant, settings: pageSettings)
        return StressReadID(day: selectedDay, zone: bundle.timeZone.identifier, generation: liveSourceGeneration,
                            session: sources.modeGeneration, revision: shownRevision, serial: bundleSerial,
                            persistedVariant: variant, choice: choice)
    }

    func toggleStressBaseline(for id: StressReadID) {
        guard !id.sample, id == stressReadID else { return }
        StressBaselinePreference.shared.toggle(id.choice, settings: pageSettings)
    }
}

/// What Today shows and the day's bundle does not carry. Each has its own answer, and a read that failed is not one that found nothing.
struct TodayReads: Sendable {
    enum Answer<Value: Sendable>: Sendable {
        case loading, failed, known(Value)

        var value: Value? {
            if case .known(let value) = self { return value }
            return nil
        }

        /// What a row shows of it.
        func shown(_ write: (Value) -> GooseShown) -> GooseShown {
            switch self {
            case .loading: .loading
            case .failed: .missing(.notLoaded)
            case .known(let value): write(value)
            }
        }
    }

    struct Stress: Sendable {
        let mean: Double?
        let reason: String?
        let isHigh: Bool
    }

    /// The day these are of. Another day's never stand.
    var dayIso = ""
    var sessions = Answer<Int>.loading
    var stress = Answer<Stress>.loading
    var ranges = Answer<[String: UsualRange]>.loading
    var behaviours = Answer<[CustomBehaviourRecord]>.loading
    /// The core's flag for the night: the skin was well above usual.
    var isFeverish = Answer<Bool>.loading
    /// Of a day that is over: its doses, and what was on board at bed.
    var pastDoses = Answer<AdherenceCalendarDay?>.loading
    var atBed = Answer<GooseOnBoard>.loading

    /// The session clock stays at the present on a past day. A golden fixture has no store.
    @MainActor
    static func read(_ model: GooseAppModel, _ bundle: GooseSnapshotBundle, clock: GooseClock.Snapshot,
                     id: StressReadID) async -> TodayReads {
        let now = clock.epochSeconds
        let dayIso = bundle.today.dayIso, timeZone = bundle.timeZone, isPast = bundle.isPastDay
        var out = TodayReads(dayIso: dayIso)
        if isPast { out.atBed = await atBed(bundle.inputs.today, moment: bundle.today.bedtimeEpochSec) }
        guard !Task.isCancelled, id == model.stressReadID else { return out }
        guard !model.isFixtureLaunch else {
            (out.sessions, out.stress, out.ranges, out.behaviours) = (.known(0), .known(Stress(mean: nil, reason: nil, isHigh: false)), .known([:]), .known([]))
            (out.pastDoses, out.isFeverish) = (.known(nil), .known(false))
            return out
        }
        async let sessions = answer {
            try await model.readStrapStore { whoop in
                let reader = try GooseLiveInputs.reader(whoop)
                // The list answers with nothing when it cannot be read. This one says so.
                _ = try await whoop.workouts(deviceId: reader.activeDeviceId, from: Int(now) - 86_400, to: Int(now), limit: 1)
                let days = PkLocalDate(iso: dayIso).map { Int(DoseDueSlots.logicalDay(nowSec: now, zone: .timeZone(timeZone)).epochDay - $0.epochDay) } ?? 0
                return await CoreRead.workouts(days: days + 2, dismissed: [], reader: reader)
                    .filter { DoseDueSlots.logicalDay(nowSec: Int64($0.startTs), zone: .timeZone(timeZone)).description == dayIso }.count
            }
        }
        async let stress = answer {
            try await model.readStrapStore { whoop in
                let day = try await id.output(reader: GooseLiveInputs.reader(whoop), now: clock.instant)
                let mean = day.dayMean.flatMap { (0.0...3.0).contains($0) ? $0 : nil }
                return Stress(mean: mean, reason: day.missingReason, isHigh: day.sustainedHigh)
            }
        }
        async let ranges = answer {
            try await model.readStrapStore { whoop in
                let reader = try GooseLiveInputs.reader(whoop)
                var out: [String: UsualRange] = [:]
                let metrics: [(key: String, metric: CoreRead.Metric)] = [("hrv", .hrv), ("rhr", .restingHr), ("resp", .respRate), ("temp", .skinTemp)]
                for (key, metric) in metrics {
                    out[key] = try await UsualRange.read(metric, before: dayIso, reader: reader)
                }
                return out
            }
        }
        async let isFeverish = answer {
            try await model.readStrapStore { whoop in
                try await CoreRead.chargeDriversChecked(dayIso, reader: try GooseLiveInputs.reader(whoop)).feverFlagged
            }
        }
        async let behaviours = answer { try await model.readJournal { try await $0.listCustomBehaviours(activeOnly: true) } }
        (out.sessions, out.stress, out.ranges, out.behaviours, out.isFeverish) = await (sessions, stress, ranges, behaviours, isFeverish)
        if isPast, !Task.isCancelled, id == model.stressReadID {
            out.pastDoses = await answer {
                try await model.readJournal { journal in
                    guard let day = PkLocalDate(iso: dayIso) else { return nil }
                    let zone = PkZone.timeZone(timeZone), schedules = try await journal.listSchedules()
                    let summary = try AdherenceCalendarEvaluator.evaluate(
                        schedules: schedules, doses: try await journal.slotDoses(schedules, from: day, to: day, nowSec: now, zone: zone),
                        fromDayIso: dayIso, toDayIso: dayIso, todayIso: DoseDueSlots.logicalDay(nowSec: now, zone: zone).description, nowEpochSec: now,
                        zone: zone, skippedSlotKeys: DoseDueSlots.skippedSlotKeys(try await journal.listFoodSuppressions(), schedules: schedules, zone: zone))
                    return summary.days.first
                }
            }
        }
        return out
    }

    @MainActor
    private static func answer<Value: Sendable>(_ read: () async throws -> Value) async -> Answer<Value> {
        do { return .known(try await read()) } catch { return .failed }
    }

    private static func atBed(_ input: TodayInputs, moment: Int64) async -> Answer<GooseOnBoard> {
        await Task.detached { () -> Answer<GooseOnBoard> in
            guard let doses = try? input.doses.map({ try $0.pkInput() }),
                  let overrides = try? input.compoundOverrides.map({
                      try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
                  }),
                  let onBoard = try? GooseOnBoard.at(moment, doses: doses, meals: input.mealEpochsSec, zone: input.zone.pkZone,
                                                     customCompounds: input.customCompounds, compoundOverrides: overrides, bodyContext: input.bodyContext)
            else { return .failed }
            return .known(onBoard)
        }.value
    }
}

// MARK: - Names that pages of other areas still call

/// Three answers that pages of other areas read from Today's old dial. Each goes with its last caller.
enum TodayHorologyDial {
    /// The at-bed caffeine as the old pages print it: whole from 1 mg, else as a level.
    static func atBedAmount(_ mg: Double) -> String? {
        guard mg.isFinite else { return nil }
        return mg < 1 ? GooseFormat.level(mg) : GooseFormat.number(mg)
    }

    static func membershipHeadline(_ membership: ChannelMembershipV4) -> String {
        "\(membership.onBoardIds.count) on board · \(membership.ringedIds.count) ringed · \(membership.omittedChannelIds.count) omitted"
    }

    /// The caffeine doses that its levels are made without, from caffeine's own row on board.
    static func caffeineLeftOut(_ bundle: GooseSnapshotBundle) -> DosesLeftOut? {
        JournalPage.onBoard(bundle)
            .first { JournalPage.canonical($0.compoundId) == PkCompoundCatalog.caffeine.id }?.dosesLeftOut
    }
}

/// The words of the sleep history for a need that was carried from an earlier night.
enum TodayVitalsLayout {
    /// `need from Tue` when tonight's sleep need was carried from an earlier night (`GooseLiveInputs.storedSleepNeed`);
    /// nil when it is tonight's own or there is none. `spoken`: the weekday in full (`need from Tuesday`), for VoiceOver.
    static func carriedSleepNeedText(_ metrics: GooseDayMetrics, spoken: Bool = false) -> String? {
        guard metrics.sleepNeedMinutes != nil,
              let carried = metrics.provenance?[GooseLiveInputs.carriedSleepNeedKey] else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = .gmt
        let night = Date(timeIntervalSince1970: TimeInterval(carried.measuredAtEpochSec))
        let format: Date.FormatString = spoken ? "\(weekday: .wide)" : "\(weekday: .abbreviated)"
        let dayName = night.formatted(Date.VerbatimFormatStyle(format: format,
                                                               locale: Locale(identifier: "en_US_POSIX"),
                                                               timeZone: .gmt, calendar: calendar))
        return "need from \(dayName)"
    }
}

// MARK: - Recovery bands

/// The colours every surface shares (dial ambient, Today bento, Recovery detail). Which band a score is in is the core's
/// rule (`RecoveryScorer.band`).
enum GooseRecoveryBand {
    /// The whole number a page prints, half up as Core rounds it, so the colour can never belong to another number.
    static func shown(_ pct: Double) -> Double { pct.rounded() }
    static func text(_ pct: Double?) -> String? { GooseFormat.number(pct.map(shown)) }

    static func role(_ pct: Double) -> GooseColorRole {
        pick(pct, green: .signalRecoveryHigh, yellow: .signalRecoveryMid, red: .signalRecoveryLow)
    }

    static func core21Color(_ pct: Double) -> Core21Color {
        pick(pct, green: .recoveryMint, yellow: .caffeineAmber, red: .dangerRose)
    }

    static func washTone(_ pct: Double) -> GooseWashTone {
        pick(pct, green: .mint, yellow: .caffeine, red: .danger)
    }

    private static func pick<T>(_ pct: Double, green: T, yellow: T, red: T) -> T {
        switch RecoveryScorer.band(pct) {
        case "green": green
        case "yellow": yellow
        default: red
        }
    }

    /// The latest scored day before the one the bundle shows, with its date: every number comes from that one day, so an
    /// open night's `Ref` cards never mix one day's Recovery with another day's HRV.
    static func priorScored(from bundle: GooseSnapshotBundle) -> (day: PkLocalDate, metrics: GooseDayMetrics)? {
        for windowDays in [21, 90] {
            let lanes = bundle.trends.lanes(days: windowDays)
            guard let recovery = lanes.first(where: { $0.lane == .recovery }), let start = PkLocalDate(iso: recovery.startDayIso) else { continue }
            let recVals = recovery.values.values
            guard let idx = recVals.indices.dropLast().last(where: { recVals[$0].isFinite && recVals[$0] > 0 }) else { continue }
            func sample(_ lane: GooseTrendLane) -> Double? {
                guard let vals = lanes.first(where: { $0.lane == lane })?.values.values,
                      vals.indices.contains(idx), vals[idx].isFinite, vals[idx] > 0 else { return nil }
                return Double(vals[idx])
            }
            return (start.plusDays(Int64(idx)), GooseDayMetrics(
                recoveryPct: Double(recVals[idx]),
                sleepMinutes: sample(.sleep),
                hrvMs: sample(.hrv),
                restingHrBpm: sample(.restingHr)
            ))
        }
        return nil
    }
}

/// While a day's bundle builds: one quiet line, never a spinner wall. If it failed, why, and a way to read it again.
struct GooseLoadingLine: View {
    let error: String?
    @Environment(GooseAppModel.self) private var model: GooseAppModel?

    static let retry = CoreAction("day.retry", "Retry")

    var body: some View {
        GooseState(model: StateSpec(kind: error == nil ? .loading : .errorRetry,
                                   message: error.map { "Could not load: \($0)" } ?? "Loading…",
                                   action: error == nil ? nil : Self.retry, compact: true)) { event in
            if case .retry = event.operation { model?.refresh() }
        }
    }
}
