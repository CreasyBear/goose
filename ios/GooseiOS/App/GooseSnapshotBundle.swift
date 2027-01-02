import Foundation
import GooseAppState
import GooseBiohack
import GooseCore
import StrandAnalytics
import StrandCore
import WhoopStore

/// Whose data shows. `GooseSourcesController.mode` is `.demo` while sample data shows, and so are the receipts of what was done
/// in it.
///
/// A bundle that was read from stores is `.live`, the sample person's too: a page draws both in the same way. Only the bundle of
/// a golden fixture, which has no store behind it, is `.demo`.
enum GooseDataMode: String, Sendable, Equatable, Identifiable {
    case demo
    case live
    var id: Self { self }
}

struct GooseCircadianWindow: Sendable, Equatable {
    let range: Range<Int64>

    init(anchor: Int64) { range = (anchor - 86_400)..<(anchor + 43_200) }

    func slice<Element>(_ rows: [Element], epoch: KeyPath<Element, Int64>) -> ArraySlice<Element> {
        Self.slice(rows, from: range.lowerBound, to: range.upperBound, epoch: epoch)
    }

    /// Rows are sorted on the query axis. Each night examines only its local window.
    static func slice<Element>(_ rows: [Element], from: Int64, to: Int64,
                               epoch: KeyPath<Element, Int64>) -> ArraySlice<Element> {
        func lowerBound(_ value: Int64) -> Int {
            var low = 0
            var high = rows.count
            while low < high {
                let mid = low + (high - low) / 2
                if rows[mid][keyPath: epoch] < value { low = mid + 1 } else { high = mid }
            }
            return low
        }
        return rows[lowerBound(from)..<lowerBound(to)]
    }
}

/// Measured off-main physiology attached to a bundle for the Continuous Spacetime Instrument (`s1` 36h seam and `s3`
/// Phase Lock). Populated from `WhoopStore` via `CoreRead`; nil for a golden fixture. Views plot only these measured values and
/// never synthesize fake HR curves.
struct GooseSpacetimeTelemetry: Sendable, Equatable {
    struct HrPoint: Sendable, Equatable {
        let epochSec: Int64
        let bpm: Double
    }

    struct SleepStageSpan: Sendable, Equatable {
        let startEpochSec: Int64
        let endEpochSec: Int64
        let stage: MicroSleepStage
    }

    let hrSamples: [HrPoint]
    let sleepStages: [SleepStageSpan]
    let phaseLockNights: [PhaseLockNight]
    let isMeasured: Bool
    var window: GooseCircadianWindow? = nil
    var measuredThroughEpochSec: Int64? = nil
    var doseEvents: [GooseDoseRecord] = []
    var mealEpochsSec: [Int64] = []
    /// The day's own main night from sleep to wake, whole, whatever `window` cuts off.
    var nightHrSamples: [HrPoint] = []
    var nightStages: [SleepStageSpan] = []
    /// The core's name for that night. A change to the night is made by it, never by a start time.
    var nightRef: NightRef? = nil
    /// The user has changed that night.
    var nightEdited = false
}

/// What was logged by hand of a due dose's compound (`DueDose.loggedByHand`), for its card to say before a Take.
struct GooseDueByHand: Sendable, Equatable {
    let doses: [NearDose]
    /// The day of the slot while it is today's, so a time of that day needs no date beside it. Nil for a slot of another day.
    let plainDay: PkLocalDate?

    init(_ dose: DueDose, nowSec: Int64, zone: PkZone) {
        doses = dose.loggedByHand
        let day = DoseDueSlots.logicalDay(nowSec: dose.dueAtSec, zone: zone)
        plainDay = day == DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone) ? day : nil
    }
}

/// The vial a due dose would be drawn from (`DueDose.drawLot`), by the core's one rule. More than one usable vial is the
/// owner's to choose, so none is named and none is drawn.
enum GooseDueVial: Sendable, Equatable {
    case one(DueDoseLot)
    case several(Int)

    init?(_ dose: DueDose) {
        if let lot = dose.drawLot { self = .one(lot) } else if dose.usableLots.count > 1 { self = .several(dose.usableLots.count) } else { return nil }
    }
}

extension GooseCompoundResolver {
    /// The units a form offers for a compound: the core's (`PkCompoundSpec.units(from:)`), with mL only beside a vial that can
    /// measure it. `holding`, the unit the entry is in, is shown too when it is none of them, so the form never hides what it
    /// holds; the core then refuses the save and says why. With no compound, or one nobody knows, only the held unit.
    func offeredUnits(_ compoundId: String, from vial: InventoryLot? = nil, holding: DoseUnit) -> [DoseUnit] {
        let units = spec(compoundId)?.units(from: vial) ?? []
        return units.contains(holding) ? units : units + [holding]
    }

    /// The compound's usual dose as a form opens it: blank, in its unit, for a compound that has none.
    static func usualEntry(of spec: PkCompoundSpec) -> DoseAmountEntry {
        spec.defaultDose.amount > 0 ? DoseAmountEntry(spec.defaultDose) : DoseAmountEntry(unit: spec.defaultDose.unit)
    }
}

/// The day's night, the night of the day before and how many are recorded, as the core answers (`CoreRead.nightFigures`,
/// `nightFiguresBefore`, `nightsRecorded`). Nil where there is no sleep, and `failed` where they could not be read.
struct GooseNightPair: Equatable, Sendable {
    /// The day's night with its hours and stages (`CoreRead.night(of:)`); nil for a night stored as totals.
    var night: CoreRead.Night? = nil
    var figures: CoreRead.NightFigures? = nil
    var figuresBefore: CoreRead.NightFigures? = nil
    var nightsRecorded = 0
    var failed = false

}

/// Everything the five screens draw, built once per data change off the main actor and handed to `GooseAppModel` as
/// one immutable value. Views read it; nothing in it is recomputed in a `body`.
struct GooseSnapshotBundle: Sendable {
    let mode: GooseDataMode
    /// A base sample has a fixed R-R hour even when published through the live reader.
    /// An unmarked store uses the wearer's measured sleep window.
    let persistedSampleVariant: SampleVariant?
    var sampleVariant: SampleVariant { persistedSampleVariant ?? .base }

    init(mode: GooseDataMode, timeZone: TimeZone, inputs: GooseScreenInputs, today: TodaySnapshot,
         calibration: GooseCalibrationStatus? = nil, substances: SubstancesSnapshot, doseDetail: GooseDoseDetail,
         food: FoodDaySnapshot, trends: TrendsSnapshot, foodDay: FoodDayProjection, pkOverlay: PkOverlaySnapshot,
         sampleVariant: SampleVariant? = nil) {
        self.mode = mode
        self.timeZone = timeZone
        self.inputs = inputs
        self.today = today
        self.calibration = calibration
        self.substances = substances
        self.doseDetail = doseDetail
        self.food = food
        self.trends = trends
        self.foodDay = foodDay
        self.pkOverlay = pkOverlay
        self.persistedSampleVariant = sampleVariant
    }

    /// The zone every clock label uses: the phone's, or a golden fixture's own.
    let timeZone: TimeZone
    let inputs: GooseScreenInputs
    var today: TodaySnapshot
    var calibration: GooseCalibrationStatus? = nil
    var twinContext: GooseTwinHost.Context? = nil
    let substances: SubstancesSnapshot
    /// What the core says beside the rows of `substances.onBoard`: what is almost gone, and what was logged and has no
    /// level. Empty for a fixture file, which holds only the rows.
    var onBoardAnswer: GooseOnBoard = .none
    let doseDetail: GooseDoseDetail
    let food: FoodDaySnapshot
    let trends: TrendsSnapshot
    /// Today's core-projected food day readout and cumulative eaten / burned trace up to "now".
    let foodDay: FoodDayProjection
    /// The wearer's own compounds and half-life overrides, as every screen must resolve an id through them.
    var compounds: GooseCompoundResolver { GooseCompoundResolver(customCompounds: inputs.today.customCompounds,
                                                                 compoundOverrides: inputs.today.compoundOverrides) }
    /// Each dosed compound's level over the Doses window as a percentage of its own peak (`PkOverlaySnapshot`).
    let pkOverlay: PkOverlaySnapshot
    /// Real measured HR samples, sleep stages, and multi-night Phase Lock curves loaded off-main from `WhoopStore`.
    var spacetime: GooseSpacetimeTelemetry? = nil
    /// The core's answer to whether stored scores are being worked out again (`CoreAnalysis.historyRebuild`). Nil for a golden
    /// fixture, which has no store to ask, as is `nightPair`.
    var historyRebuild: CoreAnalysis.HistoryRebuild? = nil
    var nightPair: GooseNightPair? = nil

    /// The word beside a value that is not final yet, nil for a finished one: today's strain and steps are those so far,
    /// and a night still arriving is settling.
    func openWord(day dayIso: String, isStrain: Bool) -> String? {
        guard let openDays else { return nil }
        if isStrain { return dayIso == openDays.strainDay ? "so far" : nil }
        return dayIso == openDays.nightDay ? "Settling" : nil
    }

    /// What stands in place of a score that is not there on a day that waits for its first pass (`DayScores`): the day
    /// is being worked out, which is not "none". Nil on any other day.
    func waitingWords(_ dayIso: String) -> String? {
        scores[dayIso]?.isBeingWorkedOut == true ? GooseMissing.beingWorkedOut.text : nil
    }

    /// What a page says beside that day's Recovery or Strain: where it comes from, and that it is being worked out while
    /// Goose's own is still to come. Nil where it says nothing, and for a day without that score (`waitingWords`).
    func scoreSourceWords(_ metric: GooseMetricKind, on dayIso: String) -> String? {
        let score: CoreRead.DayScore? = switch metric {
        case .recovery: scores[dayIso]?.charge
        case .strain: scores[dayIso]?.effort
        default: nil
        }
        guard let score else { return nil }
        let named = GooseFormat.scoreWords(score.source, alsoFrom: score.alsoFrom, device: score.device)
        guard let waiting = waitingWords(dayIso) else { return named }
        return named.map { "\($0) · \(waiting.lowercased())" } ?? waiting
    }

    /// What a page of stored scores says while the core works them out again; nil when they are all of this build.
    var rebuildWords: String? {
        guard let rebuild = historyRebuild, rebuild.state != .none else { return nil }
        return GooseFormat.beingWorkedOutAgain(done: rebuild.daysDone, total: rebuild.daysTotal)
    }

    /// The same about one day: nil once that day is worked out again (`doneFrom`).
    func rebuildWords(for dayIso: String) -> String? {
        if let from = historyRebuild?.doneFrom, dayIso >= from { return nil }
        return rebuildWords
    }
    /// The palette slot of each compound's place, for every chart, legend and row dot (`GooseCompoundPalette`). A compound
    /// missing here has no curve, or was never logged, and draws a neutral dot.
    var compoundSlots: [String: Int] = [:]
    /// Every program's measured response (`ProgramResponseRollup`, with its body-weight delta and the lab intervals it
    /// spans): the golden file's own on a fixture launch, the coordinator's read otherwise.
    var programRollups: [ProgramRollupSnapshot] = []
    /// Every intake a behaviour can be derived from (`BehaviourDoseDerivation`): the logged doses of a read, or a golden
    /// fixture's own dose marks. Journal's "From your doses" reads only this.
    var behaviourIntakes: [BehaviourDoseDerivation.Intake] = []
    /// Shared Core-computed adherence calendar, 90d baseline comparisons, aligned nights, and lane availability.
    var adherenceSummary: AdherenceCalendarSnapshot = .empty(fromDayIso: "", toDayIso: "")
    var baselineComparisons: [BaselineComparisonSnapshot] = []
    var alignedNights: [AlignedNightsSnapshot] = []
    var metricAvailability: [MetricAvailabilitySnapshot] = []
    /// Optional strict v4 metadata carried straight from a `schemaVersion = 4` golden snapshot launch (nil on legacy v3 / live).
    var channelMembershipV4: ChannelMembershipV4? = nil
    var trendsV4: TrendsSnapshotV4? = nil
    var programRollupsV4: [ProgramRollupSnapshotV4]? = nil
    var doseDetailsV4: [DoseDetailSnapshotV4]? = nil
    /// The stores it was read from (`GooseStoreCoordinator.id`). A page of others is never shown (`GooseSnapshotStore`). Nil for a
    /// golden fixture, which was read from none.
    var storesId: UUID? = nil
    /// Built for a day that is over: its last instant is the end of that day, not now, so nothing on it is "now".
    var isPastDay = false
    /// Whether last night is finished, and why the day has no score. Nil on a fixture.
    var night: GooseNightStatus? = nil
    /// The next instant what is due changes: a due time, an overdue flip or the end of a snooze.
    var nextDueChangeSec: Int64? = nil
    /// When the first snoozed dose comes back, while one is put off.
    var snoozedUntilSec: Int64? = nil
    /// The vial each open slot would be drawn from, by slot key. What a card shows is what Take passes on.
    var dueVials: [String: GooseDueVial] = [:]
    /// By slot key, when the reminder for that dose comes again, while it is put off. The dose is still due, so it stays on the
    /// card, and this is what its row says beside the time (`GooseFormatter.doseSnoozed`). It ends with its day, and when the dose
    /// is taken or skipped (`DoseSnoozes`). Empty for a day that is over.
    var dueSnoozes: [String: Int64] = [:]
    /// By slot key, what was logged by hand beside that dose. A slot with nothing has no entry.
    var dueByHand: [String: GooseDueByHand] = [:]
    /// How many programs cannot be read (`DoseDueState.unreadable`). A dose of theirs may be due and is on no card, so the page says so.
    var programsNotRead = 0
    /// `23:00 assumed`, beside every figure at bedtime, when no bedtime is planned for the day.
    var bedtimeAssumed: String? = nil
    /// Where the bedtime is from, in the core's words (`GooseBedtime.words`): `Planned bedtime`, `Usual bedtime, from 12 nights` or
    /// `23:00 assumed`. Nil on a fixture.
    var bedtimeFrom: String? = nil
    /// `Assumes 75 kg`, beside a level of alcohol, when nobody gave a weight.
    var weightAssumed: String? = nil
    /// The days that are not over, from the core. Nil for a fixture, which has none.
    var openDays: CoreRead.OpenDays? = nil
    /// Each day's scores as the core shows them, by ISO day. Empty on a fixture.
    var scores: [String: CoreRead.DayScores] = [:]
    /// The same for each day of the calendar, by ISO day. The calendar's snapshot type is a golden one with no place for it.
    var calendarByHand: [String: [NearDose]] = [:]
    /// The store's vials, closed ones too, and their presets as the core reads them, for the Log dose sheet. Empty on a fixture.
    var vials: [InventoryLot] = []
    var vialPresets: [PkPreset] = []
    /// Rest Mode for this day: on now, or covering a day that is over.
    var restModeOn = false
    /// Nobody knows whether Rest Mode is on: the read of it failed, and `restModeOn` says nothing.
    var isRestModeUnread = false
    /// Days left out of baselines: Rest Mode and days tagged sick.
    var baselineExcludedDays: Set<String>? = []
    /// Each compound's level over the day's night at a fine step, as a share of the same peak as `pkOverlay`.
    var nightOverlay: PkOverlaySnapshot? = nil
    /// The same over the day shown and the 12 hours before and after now, half an hour apart. `pkOverlay` has hours between its samples.
    var dayOverlay: PkOverlaySnapshot? = nil

    /// The night's own heart rate and stages: never the evening that follows a past day.
    var nightHr: [GooseSpacetimeTelemetry.HrPoint] {
        if let measured = spacetime?.nightHrSamples, !measured.isEmpty { return measured }
        guard let arc = today.sleepArc else { return [] }
        return (spacetime?.hrSamples ?? []).filter { $0.epochSec >= arc.startEpochSec && $0.epochSec <= arc.endEpochSec }
    }

    var nightStages: [GooseSpacetimeTelemetry.SleepStageSpan] {
        if let measured = spacetime?.nightStages, !measured.isEmpty { return measured }
        guard let arc = today.sleepArc else { return [] }
        return (spacetime?.sleepStages ?? []).filter { $0.endEpochSec > arc.startEpochSec && $0.startEpochSec < arc.endEpochSec }
    }

    /// The compound's colour in `roles`: the colour of its place. One with no place is drawn in tertiary grey.
    func compoundRGBA(_ id: String, _ roles: GooseColorRoles) -> RGBA8 {
        compoundSlots[GooseCompoundPalette.key(id)].map { roles.compoundPalette[$0 % roles.compoundPalette.count] }
            ?? roles.textTertiary
    }
}

/// The inputs the bundle was built from, kept for what the snapshots do not carry (names, doses, the food week).
struct GooseScreenInputs: Sendable {
    var today: TodayInputs
    var substances: SubstancesInputs
    var doseDetail: DoseDetailInputs
    var foodDay: FoodDayInputs
    var trends: TrendsInputs
    var weekFood: [GooseFoodEntry]
    var rawWeekFood: [FoodLogEntry] = []
    var foodFacts: [String: FoodScore.FoodFacts] = [:]
    var male: Bool? = nil
    /// The wearer's weight, for the diet targets and the energy page. Nil when nobody measured or entered one.
    var weightKg: Double? = nil
    var resolvedMetrics: [String: GooseDayMetrics]? = nil
    /// A watch's SDNN, or the strap's, on each day that has no HRV. It is another measure, for a page that shows it as SDNN.
    var sdnnByDay: [String: Double] = [:]
    var journalEntries: [JournalEntry] = []
    /// Always empty: the journal holds them. The Behaviours page still asks for these on a fixture.
    var customBehaviours: [String] = []
    var dismissedSlotKeys: Set<String> = []
}

/// One compound's dose page: the statistics snapshot plus a drawable interferometer frame per tab, in the snapshot's tab
/// order (D37 B6: an array, never a dictionary walk).
struct GooseDoseDetail: Sendable {
    struct Tab: Sendable, Identifiable {
        var id: String { metricKey }
        let metricKey: String
        let label: String
        let unit: String
        let interferometer: InterferometerSnapshot
    }

    let snapshot: DoseDetailSnapshot
    let tabs: [Tab]
    /// The nights with the compound, without it and missing, for each outcome, as the core counts them. None for a
    /// fixture file, which carries no inputs to count.
    var nights: [DoseNights.Count] = []
    /// The rest and sick days could not be read, so no night is counted and the page says so.
    var daysNotLoaded = false

    /// Builds the snapshot and, for each of its tabs in array order, the interferometer frame from the same with/without
    /// split `DoseDetailSnapshot.build` makes, adjusted by the same forest (`computeAdjustedInterferometerEffects`).
    static func build(_ input: DoseDetailInputs) throws -> GooseDoseDetail {
        let snapshot = try DoseDetailSnapshot.build(input)
        let series = input.series
        let adjusted = CausalInterferometerMath.computeAdjustedInterferometerEffects(series)
        let tabs = snapshot.tabs.compactMap { tab -> Tab? in
            guard let s = series.first(where: { $0.metricKey == tab.metricKey }) else { return nil }
            let words = GooseMetricWords.forKey(tab.metricKey)
            return Tab(metricKey: tab.metricKey, label: words.label, unit: words.unit,
                       interferometer: InterferometerSnapshot(with: s.withSamples, without: s.withoutSamples, polarity: s.polarity,
                                                              adjusted: adjusted[tab.metricKey]))
        }
        return GooseDoseDetail(snapshot: snapshot, tabs: tabs, nights: input.nightCounts,
                               daysNotLoaded: input.daysLeftOutUnread)
    }
}

/// Glossary words and units for the outcome keys the snapshots use.
enum GooseMetricWords {
    static func forKey(_ key: String) -> (label: String, unit: String) {
        switch key {
        case "hrv": (GooseGlossary.hrv, "ms")
        case "rhr": (GooseGlossary.restingHr, "bpm")
        case "sleep": (GooseGlossary.sleepAsleep, "min")
        default: (key, "")
        }
    }

    static func trend(_ metric: GooseTrendMetric) -> (label: String, unit: String) {
        switch metric {
        case .hrv: (GooseGlossary.hrv, "ms")
        case .restingHr: (GooseGlossary.restingHr, "bpm")
        case .sleep: (GooseGlossary.sleep, "min")
        case .recovery: (GooseGlossary.recovery, "%")
        case .strain: (GooseGlossary.strain, "")
        }
    }
}

// MARK: - Building

enum GooseSnapshotBuilder {
    /// Every compound with a level that day, in Core's own order. `TodaySnapshot.build` keeps the first twelve, which left
    /// the rest of a longer stack uncounted and unlisted on Today.
    static func allChannels(_ input: TodayInputs, _ today: TodaySnapshot) throws -> [GooseStreamChannel] {
        guard today.channels.count >= TodaySnapshot.maxChannels else { return today.channels }
        return try TodaySnapshot.allRankedStreamChannels(
            doses: input.doses.map { try $0.pkInput() }, meals: input.mealEpochsSec,
            windowStart: today.streamWindowStartEpochSec, windowEnd: today.streamWindowEndEpochSec,
            customCompounds: input.customCompounds,
            compoundOverrides: input.compoundOverrides.map {
                try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
            },
            bodyContext: input.bodyContext, compoundPlaces: input.compoundPlaces).map(\.channel)
    }

    /// The levels over the day's night, 15 minutes apart. With no night recorded it covers 22:00 to 06:00, so what was
    /// on board is still known. Shares are of the compound's one peak (`JournalPage.peaks`), not of the night's.
    static func nightOverlay(_ bundle: GooseSnapshotBundle) throws -> PkOverlaySnapshot {
        let midnight = PkLocalDate(iso: bundle.today.dayIso)?.atStartOfDay(bundle.inputs.today.zone.pkZone) ?? bundle.today.nowEpochSec
        let start = bundle.today.sleepArc?.startEpochSec ?? midnight - 2 * 3_600
        return try overlay(bundle, from: start, to: max(start + 900, bundle.today.sleepArc?.endEpochSec ?? midnight + 6 * 3_600))
    }

    static func dayOverlay(_ bundle: GooseSnapshotBundle) throws -> PkOverlaySnapshot {
        let today = bundle.today
        return try overlay(bundle, from: min(today.streamWindowStartEpochSec, today.nowEpochSec - 12 * 3_600),
                           to: max(today.streamWindowEndEpochSec, today.nowEpochSec + 12 * 3_600))
    }

    /// The levels of every compound over that time, as shares of the compound's one peak (`JournalPage.peaks`).
    private static func overlay(_ bundle: GooseSnapshotBundle, from start: Int64, to end: Int64) throws -> PkOverlaySnapshot {
        var overlay = try PkOverlaySnapshot.build(bundle.inputs.substances, startEpochSec: start, endEpochSec: end,
                                                  compoundIds: PkOverlaySnapshot.compoundIds(bundle.inputs.substances))
        let peaks = JournalPage.peaks(bundle)
        overlay.lanes = overlay.lanes.map { lane in
            let peak = max(peaks[JournalPage.canonical(lane.compoundId)] ?? 0, lane.peakCanonical)
            guard peak > 0 else { return lane }
            return PkOverlaySnapshot.Lane(compoundId: lane.compoundId, slot: lane.slot,
                                          percentOfPeak: lane.percentOfPeak.map { $0 * lane.peakCanonical / peak },
                                          peakCanonical: peak, displayUnitLabel: lane.displayUnitLabel)
        }
        return overlay
    }

    /// The five snapshots and the PK overlay from one set of inputs. Pure and synchronous: callers run it off the main
    /// actor (`GooseStoreCoordinator`). `doseDetail` falls back to an empty page when the journal is too short to score.
    ///
    /// `compoundPlaces` is the store's own map, and every snapshot takes the same one, so a compound has one colour on every
    /// page.
    static func build(mode: GooseDataMode, timeZone: TimeZone, inputs: GooseScreenInputs,
                      slotReferenceEpochSec: Int64? = nil, compoundPlaces: [String: Int]? = nil,
                      sampleVariant: SampleVariant? = nil) throws -> GooseSnapshotBundle {
        var inputs = inputs
        let logged = inputs.today.doses + inputs.substances.doses + inputs.trends.doses
        let places = compoundPlaces ?? inputs.today.compoundPlaces
            ?? GooseCompoundPlaces.withoutStore(logged.map(\.compoundId), customCompounds: inputs.today.customCompounds)
        inputs.today.compoundPlaces = places
        inputs.substances.compoundPlaces = places
        inputs.foodDay.compoundPlaces = places
        inputs.trends.compoundPlaces = places
        if inputs.foodDay.aheiWeek == nil {
            inputs.foodDay.aheiWeek = aheiWeek(
                rawEntries: inputs.rawWeekFood,
                facts: inputs.foodFacts,
                lastDay: inputs.foodDay.dayIso,
                male: inputs.male,
                timeZone: timeZone
            )
        }
        // Trends' last day is Today's day: it shows Today's own numbers, so the two pages never disagree.
        if let i = inputs.trends.days.lastIndex(where: { $0.dayIso == inputs.trends.endDayIso }) {
            let m = inputs.today.metrics
            var day = inputs.trends.days[i]
            day.hrvMs = m.hrvMs ?? day.hrvMs
            day.restingHrBpm = m.restingHrBpm ?? day.restingHrBpm
            day.sleepMinutes = m.sleepMinutes ?? day.sleepMinutes
            // The marks of an unfinished day stay: a night still arriving has no Recovery.
            day.recoveryPct = day.nightIsOpen ? nil : m.recoveryPct
            if day.recoveryPct == nil { day.recoverySource = nil }
            day.dayStrain = m.dayStrain ?? day.dayStrain
            day.spo2Pct = m.spo2Pct ?? day.spo2Pct
            inputs.trends.days[i] = day
        }
        let answeredToday = try TodaySnapshot.answer(inputs.today, slotReferenceEpochSec: slotReferenceEpochSec)
        var today = answeredToday.snapshot
        today.channels = try allChannels(inputs.today, today)
        let food = try FoodDaySnapshot.build(inputs.foodDay)
        let answered = try SubstancesSnapshot.answer(inputs.substances, slotReferenceEpochSec: slotReferenceEpochSec)
        let substances = answered.snapshot
        let trends = try TrendsSnapshot.build(inputs.trends)
        var bundle = GooseSnapshotBundle(
            mode: mode, timeZone: timeZone, inputs: inputs, today: today,
            substances: substances,
            doseDetail: try GooseDoseDetail.build(inputs.doseDetail),
            food: food,
            trends: trends,
            foodDay: GooseCore.foodDayProjection(
                from: food,
                nowEpochSec: today.nowEpochSec,
                dayISO: inputs.foodDay.dayIso,
                zoneID: timeZone.identifier,
                doses: inputs.today.doses
            ),
            pkOverlay: try PkOverlaySnapshot.build(inputs.substances, startEpochSec: substances.riverStartEpochSec,
                                                  endEpochSec: substances.riverEndEpochSec,
                                                  compoundIds: PkOverlaySnapshot.compoundIds(inputs.substances)),
            sampleVariant: sampleVariant)
        bundle.onBoardAnswer = answered.onBoard
        bundle.bedtimeAssumed = answeredToday.bedtimeAssumed
        bundle.weightAssumed = answeredToday.weightAssumed ?? answered.weightAssumed
        bundle.compoundSlots = GooseCompoundPalette.slots(places, palette: GooseCompoundTints.displayPalette)
        bundle.behaviourIntakes = BehaviourDoseDerivation.intakes(doses: logged)
        bundle.nightOverlay = try nightOverlay(bundle)
        bundle.dayOverlay = try dayOverlay(bundle)
        let pkZone = inputs.today.zone.pkZone
        let todayDate = DoseDueSlots.logicalDay(nowSec: today.nowEpochSec, zone: pkZone)
        let calFromIso = todayDate.plusDays(-83).description
        let calToIso = todayDate.plusDays(6).description
        let calSchedules = inputs.today.schedules.compactMap { try? $0.schedule() }
        let compounds = GooseCompoundResolver(
            customCompounds: inputs.today.customCompounds,
            compoundOverrides: inputs.today.compoundOverrides
        )
        var seenDoseIds = Set<String>()
        let calDoses = (inputs.today.doses + inputs.substances.doses)
            .filter { seenDoseIds.insert($0.id).inserted }
            .compactMap { GooseLiveInputs.event($0, compounds: compounds) }
        if let calSummary = try? AdherenceCalendarEvaluator.evaluate(
            schedules: calSchedules, doses: calDoses,
            fromDayIso: calFromIso, toDayIso: calToIso, todayIso: todayDate.description,
            nowEpochSec: today.nowEpochSec, zone: pkZone,
            skippedSlotKeys: inputs.today.skippedSlotKeys) {
            bundle.adherenceSummary = AdherenceCalendarSnapshot(calSummary, fromDayIso: calFromIso, toDayIso: calToIso)
            bundle.calendarByHand = Dictionary(calSummary.days.filter { !$0.loggedByHand.isEmpty }.map { ($0.dayIso, $0.loggedByHand) },
                                               uniquingKeysWith: { first, _ in first })
        } else {
            bundle.adherenceSummary = .empty(fromDayIso: calFromIso, toDayIso: calToIso)
        }
        bundle.metricAvailability = TrendsSnapshot.windows.flatMap {
            MetricAvailabilitySnapshot.lanes(of: trends, days: $0)
        }
        let seededCal = CalibrationSnapshot(
            GooseCalibrationStatus.seeded(from: inputs.trends.days, through: inputs.trends.endDayIso))
        bundle.baselineComparisons = BaselineComparisonSnapshot.lanes(
            of: trends, days: 90, calibration: seededCal)
        var seenAlignable = Set<String>()
        let alignableIds = (inputs.trends.doses + inputs.today.doses)
            .sorted { $0.takenAtEpochSec > $1.takenAtEpochSec }
            .compactMap { d -> String? in
                let cid = compounds.canonicalId(d.compoundId)
                return seenAlignable.insert(cid).inserted ? cid : nil
            }
        bundle.alignedNights = alignableIds.map {
            AlignedNightsSnapshot.build(
                compoundId: $0, doses: inputs.trends.doses, days: inputs.trends.days, zone: pkZone,
                leavingOut: inputs.trends.leavingOut)
        }
        return bundle
    }

    /// How many of the day's stream and of the river count as the heroes of their charts.
    static let heroChannelLimit = 4

    /// The river's group: the largest peaks first, at most `heroChannelLimit`.
    static func riverHeroChannels(_ s: SubstancesSnapshot) -> [SubstancesSnapshot.River] {
        Array(s.rivers.sorted { $0.peakCanonical > $1.peakCanonical }.prefix(heroChannelLimit))
    }

    /// The 7-day AHEI-2010 score (`FoodScore.week`) from the raw logged entries and food facts, nil under its minimum of days.
    static func aheiWeek(rawEntries: [FoodLogEntry],
                         facts: [String: FoodScore.FoodFacts] = [:], lastDay: String,
                         male: Bool? = nil, timeZone: TimeZone) -> GooseAheiScore? {
        guard !rawEntries.isEmpty else { return nil }
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        return FoodScore.week(entries: rawEntries, lastDay: lastDay, facts: facts, male: male, calendar: calendar).map { r in
            GooseAheiScore(score: r.score, parts: r.parts.map {
                .init(component: $0.component.rawValue, points: $0.points, amountPerDay: $0.amountPerDay, isLimit: $0.component.isLimit)
            }, loggedDays: r.loggedDays, processedShare: r.processedShare)
        }
    }
}

/// The palette slot of each compound: its place, wrapped to the palette. Place 16 looks like place 0.
enum GooseCompoundPalette {
    /// Below this RGB distance two series read as one colour on the void.
    static let minColorDistance = 90.0

    static func key(_ id: String) -> String { PkCompoundCatalog.findByIdOrAlias(id)?.id ?? id }

    static func distance(_ a: RGBA8, _ b: RGBA8) -> Double {
        let dr = Double(a.red) - Double(b.red), dg = Double(a.green) - Double(b.green), db = Double(a.blue) - Double(b.blue)
        return (dr * dr + dg * dg + db * db).squareRoot()
    }

    static func slots(_ places: [String: Int], palette: [RGBA8]) -> [String: Int] {
        palette.isEmpty ? [:] : places.mapValues { $0 % palette.count }
    }

    /// The slots where there is no store to ask (a golden fixture, a test): the same rule over the ids given, by id.
    static func assign(_ groups: [[String]], palette: [RGBA8]) -> [String: Int] {
        slots(GooseCompoundPlaces.withoutStore(groups.flatMap { $0 }), palette: palette)
    }
}

extension GooseDoseDetail {
    /// The dose page a golden fixture carries. The statistics are the file's own; the interferometer frames are not in
    /// the contract (they are a drawing of the same with/without split), so a fixture-booted page shows the numbers
    /// without them rather than inventing a frame.
    init(golden snapshot: DoseDetailSnapshot?, startDayIso: String) {
        self.init(snapshot: snapshot ?? DoseDetailSnapshot(compoundId: "", startDayIso: startDayIso, days: 0,
                                                           tabs: [], kde: nil, impact: [], byAdjustedP: []),
                  tabs: [])
    }
}
