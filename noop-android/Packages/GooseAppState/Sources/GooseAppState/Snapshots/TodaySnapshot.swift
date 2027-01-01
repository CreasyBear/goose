import Foundation
import GooseBiohack

/// Everything the Today screen's snapshot is built from.
public struct TodayInputs: Codable, Sendable, Hashable {
    public var zone: GooseZoneRecord
    /// The only clock. The dial's window, its `dayIso` and the adherence cell are all derived from this instant under
    /// the `04:00`-to-`03:59` rule (`DoseDueSlots.logicalDay`), so no caller can hand the screen a second "today".
    public var nowEpochSec: Int64
    /// The biological day the dial shows when the wearer has paged back to a past one, as `YYYY-MM-DD`; `nil` for the
    /// day `nowEpochSec` falls in. It names a day and never a window: the `04:00` bounds are always derived here. A day
    /// that has not opened yet is refused, so this cannot become a second, later "today".
    public var dayIso: String?
    /// The core's bedtime for the day, planned or usual (`GooseBedtime.known`). Nil when nobody knows one: it is assumed then.
    public var plannedBedtimeEpochSec: Int64?
    /// Today's doses plus at least 8 days of history (channel peaks are normalised against the last 8 days).
    public var doses: [GooseDoseRecord]
    public var mealEpochsSec: [Int64]
    public var schedules: [GooseScheduleRecord]
    public var metrics: GooseDayMetrics
    /// Last night's main sleep, for the sleep arc and the wake milestone.
    public var mainNight: GooseSpan?
    /// The overnight heart-rate nadir the host found, if any.
    public var nadirEpochSec: Int64?
    /// Whether each recent day met its Momentum goal, by ISO day.
    public var momentumDays: [MomentumDay]
    /// Civil days for the twin's unlock ledger, any order.
    public var archive: [GooseArchiveDay]
    public var activeStackCount: Int
    public var customCompounds: [PkCompoundSpec]
    public var compoundOverrides: [GooseCompoundOverrideRecord]
    /// The older way to give the groups. Empty reads as "not given", so it cannot say that nothing is due: `due` can.
    public var dueGroups: [GooseDueGroupSummary]
    public var activeLotAlerts: [LotSupplyAlert]
    public var empiricalResponseCues: [BodyResponseCue]
    /// What the store says is due at `nowEpochSec`. Given, it is the whole answer, and an empty one means nothing is due.
    /// `nil` means no list was given, and the snapshot works out its own.
    public var due: GooseDueList?
    /// The slots the wearer has skipped, for a source with no store to ask (Sample Mode). The list the snapshot works out leaves
    /// them out. Not read when `due` is given.
    public var skippedSlotKeys: Set<String>
    /// The store's place of each compound (`BiohackStore.compoundPlaces`), which gives every curve its colour. `nil` where
    /// there is no store to ask; the snapshot then works places out over its own compounds.
    public var compoundPlaces: [String: Int]?
    /// The wearer's body for the ethanol model (Widmark volume, Holford clearance); no other model reads it.
    /// `.standard` (75 kg, "unspecified") unless the caller resolved a real one with `PkBodyContext.resolved`.
    ///
    /// Not part of the JSON form: it is neither encoded nor decoded, so the wire shape of these inputs is unchanged and
    /// a decoded value always carries `.standard`. A caller that needs the body across a JSON hop passes it separately.
    public var bodyContext: PkBodyContext

    public struct MomentumDay: Codable, Sendable, Hashable {
        public var dayIso: String
        public var met: Bool
        public init(dayIso: String, met: Bool) { (self.dayIso, self.met) = (dayIso, met) }
    }

    public init(zone: GooseZoneRecord, nowEpochSec: Int64, dayIso: String? = nil, plannedBedtimeEpochSec: Int64? = nil,
                doses: [GooseDoseRecord], mealEpochsSec: [Int64] = [], schedules: [GooseScheduleRecord] = [],
                metrics: GooseDayMetrics = GooseDayMetrics(), mainNight: GooseSpan? = nil, nadirEpochSec: Int64? = nil,
                momentumDays: [MomentumDay] = [], archive: [GooseArchiveDay] = [], activeStackCount: Int = 0,
                customCompounds: [PkCompoundSpec] = [], compoundOverrides: [GooseCompoundOverrideRecord] = [],
                dueGroups: [GooseDueGroupSummary] = [], activeLotAlerts: [LotSupplyAlert] = [],
                empiricalResponseCues: [BodyResponseCue] = [], bodyContext: PkBodyContext = .standard, due: GooseDueList? = nil,
                skippedSlotKeys: Set<String> = [], compoundPlaces: [String: Int]? = nil) {
        self.zone = zone
        self.nowEpochSec = nowEpochSec
        self.dayIso = dayIso
        self.plannedBedtimeEpochSec = plannedBedtimeEpochSec
        self.doses = doses
        self.mealEpochsSec = mealEpochsSec
        self.schedules = schedules
        self.metrics = metrics
        self.mainNight = mainNight
        self.nadirEpochSec = nadirEpochSec
        self.momentumDays = momentumDays
        self.archive = archive
        self.activeStackCount = activeStackCount
        self.customCompounds = customCompounds
        self.compoundOverrides = compoundOverrides
        self.dueGroups = dueGroups
        self.activeLotAlerts = activeLotAlerts
        self.empiricalResponseCues = empiricalResponseCues
        self.bodyContext = bodyContext
        self.due = due
        self.skippedSlotKeys = skippedSlotKeys
        self.compoundPlaces = compoundPlaces
    }

    private enum CodingKeys: String, CodingKey {
        case zone, nowEpochSec, dayIso, plannedBedtimeEpochSec, doses, mealEpochsSec, schedules, metrics,
             mainNight, nadirEpochSec, momentumDays, archive, activeStackCount, customCompounds, compoundOverrides,
             dueGroups, activeLotAlerts, empiricalResponseCues, due, skippedSlotKeys, compoundPlaces
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        zone = try c.decode(GooseZoneRecord.self, forKey: .zone)
        nowEpochSec = try c.decode(Int64.self, forKey: .nowEpochSec)
        dayIso = try c.decodeIfPresent(String.self, forKey: .dayIso)
        plannedBedtimeEpochSec = try c.decodeIfPresent(Int64.self, forKey: .plannedBedtimeEpochSec)
        doses = try c.decode([GooseDoseRecord].self, forKey: .doses)
        mealEpochsSec = try c.decodeIfPresent([Int64].self, forKey: .mealEpochsSec) ?? []
        schedules = try c.decodeIfPresent([GooseScheduleRecord].self, forKey: .schedules) ?? []
        metrics = try c.decodeIfPresent(GooseDayMetrics.self, forKey: .metrics) ?? GooseDayMetrics()
        mainNight = try c.decodeIfPresent(GooseSpan.self, forKey: .mainNight)
        nadirEpochSec = try c.decodeIfPresent(Int64.self, forKey: .nadirEpochSec)
        momentumDays = try c.decodeIfPresent([MomentumDay].self, forKey: .momentumDays) ?? []
        archive = try c.decodeIfPresent([GooseArchiveDay].self, forKey: .archive) ?? []
        activeStackCount = try c.decodeIfPresent(Int.self, forKey: .activeStackCount) ?? 0
        customCompounds = try c.decodeIfPresent([PkCompoundSpec].self, forKey: .customCompounds) ?? []
        compoundOverrides = try c.decodeIfPresent([GooseCompoundOverrideRecord].self, forKey: .compoundOverrides) ?? []
        dueGroups = try c.decodeIfPresent([GooseDueGroupSummary].self, forKey: .dueGroups) ?? []
        activeLotAlerts = try c.decodeIfPresent([LotSupplyAlert].self, forKey: .activeLotAlerts) ?? []
        empiricalResponseCues = try c.decodeIfPresent([BodyResponseCue].self, forKey: .empiricalResponseCues) ?? []
        due = try c.decodeIfPresent(GooseDueList.self, forKey: .due)
        skippedSlotKeys = try c.decodeIfPresent(Set<String>.self, forKey: .skippedSlotKeys) ?? []
        compoundPlaces = try c.decodeIfPresent([String: Int].self, forKey: .compoundPlaces)
        bodyContext = .standard
    }
}

/// One compound's stream over the day: `samples` normalised to its 8-day peak (clamped to 1.5, `FIELD_NORMALIZE_CLAMP`),
/// `rawCanonicalSamples` in `displayUnitLabel`. Colour is a palette **slot** (the compound's place, `GooseCompoundPlaces`), never a colour.
public struct GooseStreamChannel: Codable, Sendable, Hashable, ExplicitNullEncoding {
    public var compoundId: String
    public var slot: Int
    public var weight: Float
    public var peakInHistoryCanonical: Double
    public var displayUnitLabel: String
    public var samples: Float32Samples
    public var rawCanonicalSamples: Float32Samples
    /// The doses of this compound that reach into the day and are in none of this curve (`PkCompoundSpec.usable`). A
    /// compound whose doses can none of them be used has no channel at all.
    public var dosesLeftOut: DosesLeftOut?
}

public enum TodayMilestoneKind: String, Codable, Sendable, CaseIterable {
    case now = "NOW", bed = "BED", nadir = "NADIR", wake = "WAKE"
}

/// The Today screen as data: numbers, ids and semantic enums only. No colours, sizes or formatted dates (R6 §2.2).
public struct TodaySnapshot: Codable, Sendable, Hashable {
    public struct Milestone: Codable, Sendable, Hashable {
        public var kind: TodayMilestoneKind
        public var epochSec: Int64
    }

    /// One dose that was taken inside the dial's biological day, for the mark a renderer draws at its instant. The dial
    /// used to pick these out of the raw dose list with a window of its own.
    public struct DoseMark: Codable, Sendable, Hashable {
        public var compoundId: String
        public var takenAtEpochSec: Int64

        public init(compoundId: String, takenAtEpochSec: Int64) {
            self.compoundId = compoundId
            self.takenAtEpochSec = takenAtEpochSec
        }
    }

    public struct Caffeine: Codable, Sendable, Hashable {
        public var activeNowMg: Double
        public var atBedtimeMg: Double
    }

    public struct Momentum: Codable, Sendable, Hashable {
        public var dayIso: String
        public var metToday: Bool
        /// Consecutive met days ending today (or yesterday, while today is still open).
        public var streakDays: Int
        public var metLast7: Int
    }

    public struct LandmarkTier: Codable, Sendable, Hashable {
        public var id: PondLandmarkId
        public var slot: PondSlotId
        public var tier: Int
    }

    public struct UnlockedProp: Codable, Sendable, Hashable {
        public var prop: TwinPropId
        public var firstUnlockedDayIso: String
    }

    public struct Twin: Codable, Sendable, Hashable {
        public var level: Int
        public var lifetimeXp: Int64
        public var wornDays: Int
        public var unlockedGearMask: Int64
        /// In `TwinPropId` declaration order (D38 B3), never dictionary order.
        public var unlockedProps: [UnlockedProp]
        /// In `PondLandmarkId` declaration order.
        public var landmarks: [LandmarkTier]
    }

    public static let maxChannels = 12

    /// The biological day the dial shows: `04:00` on this date through `03:59:59` the next morning.
    public var dayIso: String
    /// Local `04:00` on `dayIso`.
    public var streamWindowStartEpochSec: Int64
    /// Local `04:00` the next morning. The span is the true elapsed time, so a spring-forward day is 23 h of dial and a
    /// fall-back day is 25 h; a renderer must use this instead of assuming 86,400 s.
    public var streamWindowEndEpochSec: Int64
    public var sampleCount: Int
    public var nowEpochSec: Int64
    public var bedtimeEpochSec: Int64
    public var metrics: GooseDayMetrics
    public var channels: [GooseStreamChannel]
    public var milestones: [Milestone]
    /// Every dose taken in `[streamWindowStartEpochSec, streamWindowEndEpochSec)` and not after `nowEpochSec`, in time
    /// order. A planned or future-dated dose is never here: it has not been taken.
    public var doseMarks: [DoseMark]
    public var sleepArc: GooseSpan?
    public var caffeine: Caffeine
    public var momentum: Momentum
    public var dueCheckIns: [GooseDueCheckIn]
    public var twin: Twin
    public var dueGroups: [GooseDueGroupSummary]
    public var activeLotAlerts: [LotSupplyAlert]
    public var empiricalResponseCues: [BodyResponseCue]

    public init(dayIso: String, streamWindowStartEpochSec: Int64, streamWindowEndEpochSec: Int64, sampleCount: Int,
                nowEpochSec: Int64,
                bedtimeEpochSec: Int64, metrics: GooseDayMetrics, channels: [GooseStreamChannel],
                milestones: [Milestone], doseMarks: [DoseMark], sleepArc: GooseSpan?, caffeine: Caffeine, momentum: Momentum,
                dueCheckIns: [GooseDueCheckIn], twin: Twin, dueGroups: [GooseDueGroupSummary] = [],
                activeLotAlerts: [LotSupplyAlert] = [], empiricalResponseCues: [BodyResponseCue] = []) {
        self.dayIso = dayIso
        self.streamWindowStartEpochSec = streamWindowStartEpochSec
        self.streamWindowEndEpochSec = streamWindowEndEpochSec
        self.sampleCount = sampleCount
        self.nowEpochSec = nowEpochSec
        self.bedtimeEpochSec = bedtimeEpochSec
        self.metrics = metrics
        self.channels = channels
        self.milestones = milestones
        self.doseMarks = doseMarks
        self.sleepArc = sleepArc
        self.caffeine = caffeine
        self.momentum = momentum
        self.dueCheckIns = dueCheckIns
        self.twin = twin
        self.dueGroups = dueGroups
        self.activeLotAlerts = activeLotAlerts
        self.empiricalResponseCues = empiricalResponseCues
    }

    private enum CodingKeys: String, CodingKey {
        case dayIso, streamWindowStartEpochSec, streamWindowEndEpochSec, sampleCount, nowEpochSec, bedtimeEpochSec,
             metrics, channels, milestones, doseMarks, sleepArc, caffeine, momentum, dueCheckIns, twin, dueGroups, activeLotAlerts,
             empiricalResponseCues
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(dayIso, forKey: .dayIso)
        try c.encode(streamWindowStartEpochSec, forKey: .streamWindowStartEpochSec)
        try c.encode(streamWindowEndEpochSec, forKey: .streamWindowEndEpochSec)
        try c.encode(sampleCount, forKey: .sampleCount)
        try c.encode(nowEpochSec, forKey: .nowEpochSec)
        try c.encode(bedtimeEpochSec, forKey: .bedtimeEpochSec)
        try c.encode(metrics, forKey: .metrics)
        try c.encode(channels, forKey: .channels)
        try c.encode(milestones, forKey: .milestones)
        try c.encode(doseMarks, forKey: .doseMarks)
        // Golden-contract rule 2: a day with no recorded sleep writes `null`, never no key at all.
        try c.encode(sleepArc, forKey: .sleepArc)
        try c.encode(caffeine, forKey: .caffeine)
        try c.encode(momentum, forKey: .momentum)
        try c.encode(dueCheckIns, forKey: .dueCheckIns)
        try c.encode(twin, forKey: .twin)
        try c.encode(dueGroups, forKey: .dueGroups)
        try c.encode(activeLotAlerts, forKey: .activeLotAlerts)
        try c.encode(empiricalResponseCues, forKey: .empiricalResponseCues)
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        dayIso = try c.decode(String.self, forKey: .dayIso)
        streamWindowStartEpochSec = try c.decode(Int64.self, forKey: .streamWindowStartEpochSec)
        streamWindowEndEpochSec = try c.decode(Int64.self, forKey: .streamWindowEndEpochSec)
        sampleCount = try c.decode(Int.self, forKey: .sampleCount)
        nowEpochSec = try c.decode(Int64.self, forKey: .nowEpochSec)
        bedtimeEpochSec = try c.decode(Int64.self, forKey: .bedtimeEpochSec)
        metrics = try c.decode(GooseDayMetrics.self, forKey: .metrics)
        channels = try c.decode([GooseStreamChannel].self, forKey: .channels)
        milestones = try c.decode([Milestone].self, forKey: .milestones)
        doseMarks = try c.decode([DoseMark].self, forKey: .doseMarks)
        sleepArc = try c.decodeIfPresent(GooseSpan.self, forKey: .sleepArc)
        caffeine = try c.decode(Caffeine.self, forKey: .caffeine)
        momentum = try c.decode(Momentum.self, forKey: .momentum)
        dueCheckIns = try c.decode([GooseDueCheckIn].self, forKey: .dueCheckIns)
        twin = try c.decode(Twin.self, forKey: .twin)
        dueGroups = try c.decodeIfPresent([GooseDueGroupSummary].self, forKey: .dueGroups) ?? []
        activeLotAlerts = try c.decodeIfPresent([LotSupplyAlert].self, forKey: .activeLotAlerts) ?? []
        empiricalResponseCues = try c.decodeIfPresent([BodyResponseCue].self, forKey: .empiricalResponseCues) ?? []
    }

    /// The bedtime a snapshot is worked out for. `planned` is what the core gave for the day (`GooseBedtime.known`), planned or usual.
    /// Without one it is the day's local 23:00, and `assumed` says so in the words that go beside every figure at bedtime: `23:00 assumed`.
    public static func bedtime(windowStart: Int64, windowEnd: Int64, zone: PkZone, planned: Int64?) -> (epochSec: Int64, assumed: String?) {
        let bed = GooseBedtime.resolve(windowStart: windowStart, windowEnd: windowEnd, zone: zone, planned: planned)
        return (bed.epochSec, bed.source == .assumed ? bed.words : nil)
    }

    /// The dial's window: the biological day that contains `nowEpochSec`, local `04:00` to local `04:00`.
    public static func window(nowEpochSec: Int64, zone: PkZone) -> (day: PkLocalDate, start: Int64, end: Int64) {
        let day = DoseDueSlots.logicalDay(nowSec: nowEpochSec, zone: zone)
        let bounds = DoseDueSlots.logicalDayWindow(day, zone: zone)
        return (day, bounds.start, bounds.end)
    }

    /// The window of the day the inputs ask for: `dayIso` when the wearer paged back, otherwise the day of `now`.
    static func window(_ input: TodayInputs, zone: PkZone) throws -> (day: PkLocalDate, start: Int64, end: Int64) {
        guard let iso = input.dayIso else { return window(nowEpochSec: input.nowEpochSec, zone: zone) }
        guard let day = PkLocalDate(iso: iso) else { throw PkInvalidArgument("'\(iso)' is not a biological day") }
        let today = DoseDueSlots.logicalDay(nowSec: input.nowEpochSec, zone: zone)
        guard day.epochDay <= today.epochDay else {
            throw PkInvalidArgument("the biological day \(iso) has not opened yet at \(input.nowEpochSec)")
        }
        let bounds = DoseDueSlots.logicalDayWindow(day, zone: zone)
        return (day, bounds.start, bounds.end)
    }

    /// The doses the dial marks: taken, in the window, and not in the future.
    static func doseMarks(_ doses: [GooseDoseRecord], start: Int64, end: Int64, now: Int64) -> [DoseMark] {
        doses.filter { $0.takenAtEpochSec >= start && $0.takenAtEpochSec < end && $0.takenAtEpochSec <= now }
            .filter { $0.amount > 0 || $0.doseUnknown == true }
            .sorted { ($0.takenAtEpochSec, $0.id) < ($1.takenAtEpochSec, $1.id) }
            .map { DoseMark(compoundId: $0.compoundId, takenAtEpochSec: $0.takenAtEpochSec) }
    }

    public static func build(_ input: TodayInputs, slotReferenceEpochSec: Int64? = nil) throws -> TodaySnapshot {
        try answer(input, slotReferenceEpochSec: slotReferenceEpochSec).snapshot
    }

    /// The snapshot with what a page has to say beside it.
    public struct Answer: Sendable, Hashable {
        public let snapshot: TodaySnapshot
        /// The compounds that have a level that day and no channel, because `maxChannels` are sampled already. They come next in the order
        /// of the channels. A page that lists the channels names these too.
        public let moreChannelIds: [String]
        /// `23:00 assumed`, beside every figure at bedtime, when no bedtime is planned for the day.
        public let bedtimeAssumed: String?
        /// `Assumes 75 kg`, beside a level of alcohol, when nobody gave a weight.
        public let weightAssumed: String?
    }

    public static func answer(_ input: TodayInputs, slotReferenceEpochSec: Int64? = nil) throws -> Answer {
        let zone = input.zone.pkZone
        // One derived today. The dial window, `dayIso`, the due slots and the adherence cell all come from this, so the
        // `02:15` entry that belongs to yesterday's biological day can never land on today's dial (Gate 1 P0-5).
        let (day, start, end) = try window(input, zone: zone)
        let doses = try input.doses.map { try $0.pkInput() }
        let overrides = try input.compoundOverrides.map {
            try PkCompoundOverride(compoundId: $0.compoundId, overrideHalfLifeHours: $0.overrideHalfLifeHours, note: $0.note)
        }
        let meals = input.mealEpochsSec
        let (bedtime, bedtimeAssumed) = Self.bedtime(windowStart: start, windowEnd: end, zone: zone, planned: input.plannedBedtimeEpochSec)
        let ranked = try allRankedStreamChannels(doses: doses, meals: meals, windowStart: start, windowEnd: end,
                                                 customCompounds: input.customCompounds, compoundOverrides: overrides,
                                                 bodyContext: input.bodyContext, compoundPlaces: input.compoundPlaces).map(\.channel)

        var milestones: [Milestone] = []
        if input.nowEpochSec >= start && input.nowEpochSec <= end { milestones.append(Milestone(kind: .now, epochSec: input.nowEpochSec)) }
        milestones.append(Milestone(kind: .bed, epochSec: bedtime))
        if let nadir = input.nadirEpochSec { milestones.append(Milestone(kind: .nadir, epochSec: nadir)) }
        if let night = input.mainNight, night.endEpochSec >= start, night.endEpochSec <= end {
            milestones.append(Milestone(kind: .wake, epochSec: night.endEpochSec))
        }
        let arc = input.mainNight.flatMap { $0.endEpochSec > $0.startEpochSec ? $0 : nil }

        // The headline reads the wearer's own caffeine spec, so a logged half-life override moves this number and the
        // `substances` on-board number together (Gate 1 P0-7).
        let caffeineSpec = GoosePkSampling.resolveSpec(PkCompoundCatalog.caffeine.id,
                                                       customCompounds: input.customCompounds,
                                                       compoundOverrides: overrides) ?? PkCompoundCatalog.caffeine
        let caffeine = Caffeine(
            activeNowMg: try GoosePkSampling.caffeineMg(at: input.nowEpochSec, doses: doses, meals: meals, spec: caffeineSpec,
                                                        bodyContext: input.bodyContext),
            atBedtimeMg: try GoosePkSampling.caffeineMg(at: bedtime, doses: doses, meals: meals, spec: caffeineSpec,
                                                        bodyContext: input.bodyContext))
        let dueCheckIns = input.due?.checkIns
            ?? GooseScheduleSlots.pending(day: day, zone: zone, schedules: input.schedules, doses: input.doses,
                                          referenceEpochSec: slotReferenceEpochSec ?? input.nowEpochSec)
                .filter { !input.skippedSlotKeys.contains($0.slotKey) }
        let givenGroups = input.due?.groups ?? (input.dueGroups.isEmpty ? nil : input.dueGroups)
        let resolvedGroups: [GooseDueGroupSummary] = try givenGroups ?? { () throws -> [GooseDueGroupSummary] in
            guard !dueCheckIns.isEmpty else { return [] }
            let schedById = Dictionary(uniqueKeysWithValues: input.schedules.map { ($0.id, $0) })
            let items = try dueCheckIns.map { ci -> GooseDueGroupSummary.Item in
                let spec = GoosePkSampling.resolveSpec(ci.compoundId, customCompounds: input.customCompounds, compoundOverrides: overrides)
                let sched = schedById[ci.scheduleId]
                let step = sched?.steps.first { $0.stepIndex == ci.stepIndex }
                let route = step?.route ?? sched?.route ?? spec?.defaultRoute ?? .oral
                // The same rotation advice the Substances page shows, so the due row never says "no suggestion" beside it.
                let site = try SubstancesSnapshot.recommendedSite(
                    compoundId: spec?.id ?? ci.compoundId, route: route, doses: input.doses,
                    customCompounds: input.customCompounds, compoundOverrides: overrides, nowEpochSec: input.nowEpochSec)
                return GooseDueGroupSummary.Item(
                    scheduleId: ci.scheduleId, compoundId: spec?.id ?? ci.compoundId,
                    compoundName: spec?.name ?? ci.compoundId, amount: ci.doseAmount, unit: ci.doseUnit,
                    route: route,
                    formulation: step?.formulation ?? sched?.formulation ?? spec?.defaultFormulation ?? .immediateRelease,
                    stepLabel: TitrationStep.shownLabel(step?.label, DoseQuantity(ci.doseAmount, ci.doseUnit)),
                    slotKey: ci.slotKey, recommendedSite: site)
            }
            return [GooseDueGroupSummary(id: "due:\(day.description)", title: items.count == 1 ? items[0].compoundName : "Due Stack",
                                         dayIso: day.description, dueAtEpochSec: items.map { _ in slotReferenceEpochSec ?? input.nowEpochSec }.min() ?? input.nowEpochSec,
                                         items: items)]
        }()
        let snapshot = TodaySnapshot(
            dayIso: day.description, streamWindowStartEpochSec: start, streamWindowEndEpochSec: end,
            sampleCount: GoosePkSampling.sampleCount,
            nowEpochSec: input.nowEpochSec, bedtimeEpochSec: bedtime, metrics: input.metrics, channels: Array(ranked.prefix(maxChannels)),
            milestones: milestones,
            doseMarks: doseMarks(input.doses, start: start, end: end, now: input.nowEpochSec), sleepArc: arc, caffeine: caffeine, momentum: momentum(input.momentumDays, today: day),
            dueCheckIns: dueCheckIns, twin: try twin(input, zone: zone, caffeine: caffeine, bedtime: bedtime),
            dueGroups: resolvedGroups, activeLotAlerts: input.activeLotAlerts, empiricalResponseCues: input.empiricalResponseCues)
        let drawn = ranked.compactMap { GoosePkSampling.resolveSpec($0.compoundId, customCompounds: input.customCompounds) }
        return Answer(snapshot: snapshot, moreChannelIds: ranked.dropFirst(maxChannels).map(\.compoundId), bedtimeAssumed: bedtimeAssumed,
                      weightAssumed: input.bodyContext.weightAssumed(for: drawn))
    }

    /// Port of `PkFieldBuilder.buildDayWindowSeries`: every drawn compound with a dose shaping the day, normalised to its 8-day peak,
    /// ranked by today's share of that peak. All of them: `answer` cuts this list to `maxChannels` and names the rest.
    public static func allRankedStreamChannels(doses: [PkDoseInput], meals: [Int64], windowStart: Int64, windowEnd: Int64,
                                               nowEpochSec: Int64? = nil,
                                               customCompounds: [PkCompoundSpec] = [],
                                               compoundOverrides: [PkCompoundOverride] = [],
                                               bodyContext: PkBodyContext = .standard,
                                               compoundPlaces: [String: Int]? = nil) throws -> [(share: Double, rawPeak: Double, current: Double, channel: GooseStreamChannel)] {
        let end = windowEnd
        let epochs = GoosePkSampling.sampleEpochs(start: windowStart, span: end - windowStart)
        var ranked: [(share: Double, rawPeak: Double, current: Double, channel: GooseStreamChannel)] = []
        let groups = GoosePkSampling.groupByCompound(doses, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
        let everyDose = GoosePkSampling.allByCompound(doses, customCompounds: customCompounds, compoundOverrides: compoundOverrides)
        let slots = GooseCompoundPlaces.slots(compoundPlaces, drawing: groups, customCompounds: customCompounds)
        for (spec, all) in groups where GoosePkSampling.isDrawn(spec) {
            let lookback = GoosePkSampling.lookbackStart(spec, windowStart: windowStart)
            let active = all.filter { $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= end }
            if active.isEmpty { continue }
            let raw = try GoosePkSampling.levels(spec, active, at: epochs, meals: meals, bodyContext: bodyContext).central
            let todayPeak = raw.max() ?? 0
            if todayPeak <= 0 { continue }
            let history = all.filter { $0.takenAtEpochSec <= end }
            let historyPeak = try GoosePkSampling.historyPeak(spec, history, start: windowStart - 8 * GoosePkSampling.daySeconds,
                                                             end: end, meals: meals, bodyContext: bodyContext)
            let peak = historyPeak > 0 ? historyPeak : todayPeak
            let denom = max(peak, 1e-12)
            let weight: Float = (spec.halfLifeHours ?? 0) > 48.0 ? 0.45 : 1.0
            let currentVal: Double
            if let nowEpochSec {
                let pastAtNow = all.filter { $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= nowEpochSec }
                currentVal = pastAtNow.isEmpty ? 0 : (try GoosePkSampling.levels(spec, pastAtNow, at: [nowEpochSec], meals: meals, bodyContext: bodyContext).central.first ?? 0)
            } else {
                currentVal = raw.last ?? 0
            }
            let channel = GooseStreamChannel(
                compoundId: spec.id, slot: slots[spec.id] ?? 0, weight: weight,
                peakInHistoryCanonical: peak, displayUnitLabel: GoosePkSampling.displayUnitLabel(spec),
                samples: Float32Samples(raw.map { Float($0 / denom).clamped(0, 1.5) }), rawCanonicalSamples: raw.floats,
                dosesLeftOut: spec.usable(everyDose[spec.id, default: []].filter {
                    $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= end
                }).leftOut)
            ranked.append((todayPeak / peak, todayPeak, currentVal, channel))
        }
        // Kotlin & iOS: unrounded share desc, then raw peak desc, then id (UTF-16 order).
        ranked.sort { a, b in
            if a.share != b.share { return a.share > b.share }
            if a.rawPeak != b.rawPeak { return a.rawPeak > b.rawPeak }
            return Array(a.channel.compoundId.utf16).lexicographicallyPrecedes(Array(b.channel.compoundId.utf16))
        }
        return ranked
    }

    static func momentum(_ days: [TodayInputs.MomentumDay], today: PkLocalDate) -> Momentum {
        var metByDay: [Int64: Bool] = [:]
        for d in days { if let date = PkLocalDate(iso: d.dayIso) { metByDay[date.epochDay] = d.met } }
        let metToday = metByDay[today.epochDay] ?? false
        var cursor = metToday ? today : today.plusDays(-1)
        var streak = 0
        while metByDay[cursor.epochDay] == true {
            streak += 1
            cursor = cursor.plusDays(-1)
        }
        let last7 = (0..<7).filter { metByDay[today.plusDays(-Int64($0)).epochDay] == true }.count
        return Momentum(dayIso: today.description, metToday: metToday, streakDays: streak, metLast7: last7)
    }

    static func twin(_ input: TodayInputs, zone: PkZone, caffeine: Caffeine, bedtime: Int64) throws -> Twin {
        let archive = input.archive.compactMap { d in PkLocalDate(iso: d.dayIso).map { ($0, d) } }
            .sorted { $0.0 < $1.0 }.map { $0.1.ledgerRecord }
        let ledger = ActivityUnlockLedger.evaluate(archive)
        let local = zone.localSeconds(atEpoch: input.nowEpochSec)
        let minuteOfDay = Int(GooseScheduleSlots.floorMod(local, 86_400) / 60)
        let bedMinute = Int(GooseScheduleSlots.floorMod(zone.localSeconds(atEpoch: bedtime), 86_400) / 60)
        let snap = try GooseTwinSignalSnapshot(
            monotonicElapsedMs: 0, wallEpochSec: input.nowEpochSec,
            civilDateIso: PkLocalDate(epochSec: input.nowEpochSec, zone: zone).description, localMinuteOfDay: minuteOfDay,
            plannedBedtimeMinuteOfDay: bedMinute, hrvRmssdMs: input.metrics.hrvMs,
            restingHrBpm: input.metrics.restingHrBpm.map { Int($0.rounded()) }, sleepMinutes: input.metrics.sleepMinutes,
            dayStrain: input.metrics.dayStrain, caffeineActiveNowMg: caffeine.activeNowMg, caffeineAtBedtimeMg: caffeine.atBedtimeMg,
            lastMealEpochSec: input.mealEpochsSec.filter { $0 <= input.nowEpochSec }.max())
        let landmarks = GoosePondWorldEngine.projectLandmarks(
            PondLandmarkUnlockInputs(ledger: ledger, activeStackCount: input.activeStackCount), snap)
        return Twin(level: ledger.level, lifetimeXp: ledger.lifetimeXp, wornDays: ledger.wornDaysCount,
                    unlockedGearMask: ledger.unlockedGearMask,
                    unlockedProps: ledger.firstUnlockedDatesInPropOrder.map { UnlockedProp(prop: $0.prop, firstUnlockedDayIso: $0.date) },
                    landmarks: GoosePondWorldEngine.landmarksInOrder(landmarks).map { LandmarkTier(id: $0.id, slot: $0.slot, tier: $0.tier) })
    }
}

extension GooseCompoundPlaces {
    /// The palette slot of every compound among `doses` that has a curve: its place in the store, wrapped to the palette. A
    /// dose the store does not hold, such as one read out of a food entry, gets the place the store would give it next.
    static func slots(_ places: [String: Int]?, drawing doses: [(compoundId: String, takenAtEpochSec: Int64)],
                      customCompounds: [PkCompoundSpec]) -> [String: Int] {
        let current: [String: Int]
        if let places {
            current = assign(places, firstDoses: doses, customCompounds: customCompounds)
        } else {
            current = withoutStore(doses.map(\.compoundId), customCompounds: customCompounds)
        }
        return current.mapValues { $0 % GooseColorRoles.dark.compoundPalette.count }
    }

    static func slots(_ places: [String: Int]?, drawing groups: [(spec: PkCompoundSpec, doses: [PkDoseInput])],
                      customCompounds: [PkCompoundSpec]) -> [String: Int] {
        slots(places, drawing: groups.flatMap { group in
            group.doses.map { (compoundId: group.spec.id, takenAtEpochSec: $0.takenAtEpochSec) }
        }, customCompounds: customCompounds)
    }
}

extension Float {
    func clamped(_ lo: Float, _ hi: Float) -> Float { Swift.min(Swift.max(self, lo), hi) }
}
