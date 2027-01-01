import Foundation
import GooseBiohack

// HONEST-FLOOR (R6 §2.4, R6-02a verdicts): Today (6.146 ms), Substances (4.905 ms) and Dose detail (9.507 ms) missed the
// 2.0 ms p95 gate, so Android receives only `Core*` numerical records for them: numbers, ids and slot keys, sample arrays
// as `Float32Base64`. Kotlin keeps its own presentation assembly (`TodayTimeStreamEngine`, `WaterfallMath`, copy).
// iOS calls the full snapshots directly; each `Core*` record is a projection of its full snapshot, never a second build.

package struct CoreTodaySnapshot: Codable, Sendable, Hashable {
    package struct Channel: Codable, Sendable, Hashable {
        package var compoundId: String
        package var slot: Int
        package var weight: Float
        package var peakInHistoryCanonical: Double
        package var samples: Float32Samples
        package var rawCanonicalSamples: Float32Samples
        /// The doses of this compound that are in none of this curve.
        package var dosesLeftOut: DosesLeftOut?
    }

    package struct Milestone: Codable, Sendable, Hashable {
        package var kind: TodayMilestoneKind
        package var epochSec: Int64
    }

    package struct CheckIn: Codable, Sendable, Hashable {
        package var slotKey: String
        package var compoundId: String
        package var doseAmount: Double
        package var doseUnit: DoseUnit
        package var scheduledEpochSec: Int64
        package var stepIndex: Int
    }

    /// The biological day these numbers are for. A client asks for a day and keeps the answer when this matches.
    package var dayIso: String
    /// Local `04:00` on `dayIso`.
    package var windowStartEpochSec: Int64
    /// Local `04:00` the next morning: 23 h or 25 h later across a DST change.
    package var windowEndEpochSec: Int64
    package var nowEpochSec: Int64
    package var bedtimeEpochSec: Int64
    package var channels: [Channel]
    /// The compounds with a level that day and no channel, next in order (`TodaySnapshot.answer`). Absent when there are none.
    package var moreChannelIds: [String]?
    package var milestones: [Milestone]
    package var doseMarks: [TodaySnapshot.DoseMark]
    package var sleepArc: GooseSpan?
    package var caffeineActiveNowMg: Double
    package var caffeineAtBedtimeMg: Double
    package var momentumStreakDays: Int
    package var momentumMetToday: Bool
    package var momentumMetLast7: Int
    package var dueCheckIns: [CheckIn]
    package var twinLevel: Int
    package var twinLifetimeXp: Int64
    package var twinUnlockedGearMask: Int64
    /// Landmark tiers in `PondLandmarkId` declaration order.
    package var landmarkTiers: [Int]
    /// What is on board now, or at bedtime of a day that is over: the count and the compounds that Today prints.
    package var onBoard: GooseOnBoard
    /// `23:00 assumed` and `Assumes 75 kg` (`TodaySnapshot.Answer`). Each is absent when nothing is assumed.
    package var bedtimeAssumed: String?
    package var weightAssumed: String?

    package init(_ answer: TodaySnapshot.Answer, onBoard: GooseOnBoard) {
        let s = answer.snapshot
        self.onBoard = onBoard
        bedtimeAssumed = answer.bedtimeAssumed
        weightAssumed = answer.weightAssumed
        moreChannelIds = answer.moreChannelIds.isEmpty ? nil : answer.moreChannelIds
        dayIso = s.dayIso
        windowStartEpochSec = s.streamWindowStartEpochSec
        windowEndEpochSec = s.streamWindowEndEpochSec
        nowEpochSec = s.nowEpochSec
        bedtimeEpochSec = s.bedtimeEpochSec
        channels = s.channels.map {
            Channel(compoundId: $0.compoundId, slot: $0.slot, weight: $0.weight, peakInHistoryCanonical: $0.peakInHistoryCanonical,
                    samples: $0.samples, rawCanonicalSamples: $0.rawCanonicalSamples, dosesLeftOut: $0.dosesLeftOut)
        }
        milestones = s.milestones.map { Milestone(kind: $0.kind, epochSec: $0.epochSec) }
        doseMarks = s.doseMarks
        sleepArc = s.sleepArc
        caffeineActiveNowMg = s.caffeine.activeNowMg
        caffeineAtBedtimeMg = s.caffeine.atBedtimeMg
        momentumStreakDays = s.momentum.streakDays
        momentumMetToday = s.momentum.metToday
        momentumMetLast7 = s.momentum.metLast7
        dueCheckIns = s.dueCheckIns.map {
            CheckIn(slotKey: $0.slotKey, compoundId: $0.compoundId, doseAmount: $0.doseAmount, doseUnit: $0.doseUnit,
                    scheduledEpochSec: $0.scheduledEpochSec, stepIndex: $0.stepIndex)
        }
        twinLevel = s.twin.level
        twinLifetimeXp = s.twin.lifetimeXp
        twinUnlockedGearMask = s.twin.unlockedGearMask
        landmarkTiers = s.twin.landmarks.map(\.tier)
    }
}

package struct CoreSubstancesSnapshot: Codable, Sendable, Hashable {
    package struct River: Codable, Sendable, Hashable {
        package var compoundId: String
        package var slot: Int
        package var peakCanonical: Double
        package var centralSamples: Float32Samples
        package var totalSamples: Float32Samples
    }

    package struct OnBoard: Codable, Sendable, Hashable {
        package var compoundId: String
        package var displayUnitLabel: String
        package var activeNowCanonical: Double
        package var clearBelowEpochSec: Int64?
        package var halfLifeHours: Double?
        package var fractionRemainingInOneHour: Double?
        /// The doses of this compound that are in none of this level.
        package var dosesLeftOut: DosesLeftOut?
    }

    package struct Forecast: Codable, Sendable, Hashable {
        package var scheduleId: String
        package var compoundId: String
        package var startEpochSec: Int64
        package var stepSec: Int64
        package var plannedDoseEpochsSec: [Int64]
        package var centralSamples: Float32Samples
    }

    package struct Overlap: Codable, Sendable, Hashable {
        package var kind: GooseOverlapKind
        package var compoundIds: [String]
        package var startEpochSec: Int64
        package var endEpochSec: Int64
        package var headline: String
        package var detail: String
        package var citation: String
    }

    package var riverStartEpochSec: Int64
    package var riverEndEpochSec: Int64
    package var nowEpochSec: Int64
    package var rivers: [River]
    package var onBoard: [OnBoard]
    package var onBoardMassTotalMg: Double
    /// Beside the rows of `onBoard`: what is almost gone, and what was logged and has no level (`GooseOnBoard`).
    package var almostGoneIds: [String]
    package var withoutLevelIds: [String]
    package var forecasts: [Forecast]
    package var overlaps: [Overlap]
    package var dueCheckIns: [CoreTodaySnapshot.CheckIn]

    /// `Assumes 75 kg`, beside a level of alcohol. Absent when the weight was given.
    package var weightAssumed: String?

    package init(_ answer: (snapshot: SubstancesSnapshot, onBoard: GooseOnBoard, weightAssumed: String?)) {
        weightAssumed = answer.weightAssumed
        let s = answer.snapshot
        almostGoneIds = answer.onBoard.almostGoneIds
        withoutLevelIds = answer.onBoard.withoutLevelIds
        riverStartEpochSec = s.riverStartEpochSec
        riverEndEpochSec = s.riverEndEpochSec
        nowEpochSec = s.nowEpochSec
        rivers = s.rivers.map {
            River(compoundId: $0.compoundId, slot: $0.slot, peakCanonical: $0.peakCanonical, centralSamples: $0.centralSamples,
                  totalSamples: $0.totalSamples)
        }
        onBoard = s.onBoard.map {
            OnBoard(compoundId: $0.compoundId, displayUnitLabel: $0.displayUnitLabel,
                    activeNowCanonical: $0.activeNowCanonical, clearBelowEpochSec: $0.clearBelowEpochSec,
                    halfLifeHours: $0.halfLifeHours, fractionRemainingInOneHour: $0.fractionRemainingInOneHour,
                    dosesLeftOut: $0.dosesLeftOut)
        }
        onBoardMassTotalMg = s.onBoardMassTotalMg
        forecasts = s.forecasts.map {
            Forecast(scheduleId: $0.scheduleId, compoundId: $0.compoundId, startEpochSec: $0.startEpochSec, stepSec: $0.stepSec,
                     plannedDoseEpochsSec: $0.plannedDoseEpochsSec, centralSamples: $0.centralSamples)
        }
        overlaps = s.overlaps.map {
            Overlap(kind: $0.kind, compoundIds: $0.compoundIds, startEpochSec: $0.startEpochSec, endEpochSec: $0.endEpochSec,
                    headline: $0.headline, detail: $0.detail, citation: $0.citation)
        }
        dueCheckIns = s.dueCheckIns.map {
            CoreTodaySnapshot.CheckIn(slotKey: $0.slotKey, compoundId: $0.compoundId, doseAmount: $0.doseAmount, doseUnit: $0.doseUnit,
                                      scheduledEpochSec: $0.scheduledEpochSec, stepIndex: $0.stepIndex)
        }
    }
}

package struct CoreDoseDetailSnapshot: Codable, Sendable, Hashable {
    package struct Tab: Codable, Sendable, Hashable {
        package var metricKey: String
        package var nWith: Int
        package var nWithout: Int
        package var meanWith: Float
        package var meanWithout: Float
        package var meanDiff: Float
        package var lag1Rho: Float
        package var ar1Vif: Float
        package var adjustedCiLow: Float
        package var adjustedCiHigh: Float
        package var rawP: Double?
        package var holmP: Double?
        package var powered: Bool
        package var tone: EffectSignalTone
    }

    package struct ImpactRow: Codable, Sendable, Hashable {
        package var canonical: String
        package var outcome: String
        package var nYes: Int
        package var nNo: Int
        package var lagDays: Int
        package var effectDelta: Double?
        package var ciLow: Double?
        package var ciHigh: Double?
        package var pValue: Double?
        package var adjustedP: Double?
        package var byRejected: Bool
        package var ranked: Bool
        /// `DoseDetailSnapshot.ImpactRow.leftOut`.
        package var leftOut: Int
    }

    package var compoundId: String
    package var tabs: [Tab]
    package var kdeBandwidthWith: Float?
    package var kdeGrid: Float32Samples?
    package var kdeWith: Float32Samples?
    package var kdeWithout: Float32Samples?
    package var impact: [ImpactRow]
    package var byAdjustedP: [Double]
    /// `true` when the rest and sick days could not be read, so that nothing is compared here. Left out otherwise.
    package var daysNotLoaded: Bool?

    package init(_ s: DoseDetailSnapshot) {
        compoundId = s.compoundId
        tabs = s.tabs.map {
            Tab(metricKey: $0.metricKey, nWith: $0.nWith, nWithout: $0.nWithout, meanWith: $0.meanWith, meanWithout: $0.meanWithout,
                meanDiff: $0.meanDiff, lag1Rho: $0.lag1Rho, ar1Vif: $0.ar1Vif, adjustedCiLow: $0.adjustedCiLow,
                adjustedCiHigh: $0.adjustedCiHigh, rawP: $0.rawP, holmP: $0.holmP, powered: $0.powered, tone: $0.tone)
        }
        kdeBandwidthWith = s.kde?.bandwidthWith
        kdeGrid = s.kde?.grid
        kdeWith = s.kde?.densityWith
        kdeWithout = s.kde?.densityWithout
        impact = s.impact.map {
            ImpactRow(canonical: $0.canonical, outcome: $0.outcome, nYes: $0.nYes, nNo: $0.nNo, lagDays: $0.lagDays,
                      effectDelta: $0.effectDelta, ciLow: $0.ciLow, ciHigh: $0.ciHigh, pValue: $0.pValue, adjustedP: $0.adjustedP,
                      byRejected: $0.byRejected, ranked: $0.ranked, leftOut: $0.leftOut)
        }
        byAdjustedP = s.byAdjustedP
    }
}
