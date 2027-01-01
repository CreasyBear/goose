import Foundation
import GooseAppState
import GooseBiohack
import StrandAnalytics
import StrandCore
import WhoopStore

/// One dated daily observation sent to `GooseCore.weekBaselines(_:)` (`DC-COREDB-2113`, `DC-COREDB-3621`).
package struct BaselinePoint: Codable, Sendable, Equatable {
    package let day: String
    package let value: Double

    package init(day: String, value: Double) {
        self.day = day
        self.value = value
    }
}

/// Ordered daily series for a single stable metric identifier (`MetricId.wireKey`).
package struct MetricSeries: Codable, Sendable, Equatable {
    package let id: String
    package let points: [BaselinePoint]

    package init(id: String, points: [BaselinePoint]) {
        self.id = id
        self.points = points
    }
}

/// Read-only, deterministic prior-week baseline request (`read.weekBaselines`, `DC-COREDB-3621`).
///
/// Evaluates `shownDay - 7` through `shownDay - 1` inclusive under an explicit `zone`, strictly
/// excluding `shownDay` and any rest or sick days supplied via `ComparesNights` (`daysLeftOut`).
package struct WeekBaselinesRequest: Codable, Sendable, Equatable, ComparesNights {
    package let shownDay: PkLocalDate
    package let zone: GooseZoneRecord
    package let series: [MetricSeries]
    package var daysLeftOut: [String]
    package var daysLeftOutUnread: Bool

    package init(
        shownDay: PkLocalDate,
        zone: GooseZoneRecord = .utc,
        series: [MetricSeries],
        daysLeftOut: [String] = [],
        daysLeftOutUnread: Bool = false
    ) {
        self.shownDay = shownDay
        self.zone = zone
        self.series = series
        self.daysLeftOut = daysLeftOut
        self.daysLeftOutUnread = daysLeftOutUnread
    }

    package init?(
        shownDayIso: String,
        zone: GooseZoneRecord = .utc,
        series: [MetricSeries],
        daysLeftOut: [String] = [],
        daysLeftOutUnread: Bool = false
    ) {
        guard let parsed = PkLocalDate(iso: shownDayIso),
              Self.isValidZone(zone)
        else { return nil }
        self.init(
            shownDay: parsed,
            zone: zone,
            series: series,
            daysLeftOut: daysLeftOut,
            daysLeftOutUnread: daysLeftOutUnread
        )
    }

    package var stretch: (from: String, to: String) {
        (from: shownDay.plusDays(-7).description, to: shownDay.plusDays(-1).description)
    }

    private enum CodingKeys: String, CodingKey {
        case shownDay
        case zone
        case series
        case daysLeftOut
        case daysLeftOutUnread
    }

    package init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        let rawDay = try c.decode(String.self, forKey: .shownDay)
        guard let parsedDay = PkLocalDate(iso: rawDay) else {
            throw DecodingError.dataCorruptedError(
                forKey: .shownDay,
                in: c,
                debugDescription: "Invalid Gregorian ISO shownDay: \(rawDay)"
            )
        }
        let decodedZone = try c.decode(GooseZoneRecord.self, forKey: .zone)
        guard Self.isValidZone(decodedZone) else {
            throw DecodingError.dataCorruptedError(
                forKey: .zone,
                in: c,
                debugDescription: "Invalid civil zone offset or unordered transition schedule"
            )
        }
        self.shownDay = parsedDay
        self.zone = decodedZone
        self.series = try c.decodeIfPresent([MetricSeries].self, forKey: .series) ?? []
        self.daysLeftOut = try c.decodeIfPresent([String].self, forKey: .daysLeftOut) ?? []
        self.daysLeftOutUnread = try c.decodeIfPresent(Bool.self, forKey: .daysLeftOutUnread) ?? false
    }

    package func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(shownDay.description, forKey: .shownDay)
        try c.encode(zone, forKey: .zone)
        try c.encode(series, forKey: .series)
        try c.encode(daysLeftOut, forKey: .daysLeftOut)
        try c.encode(daysLeftOutUnread, forKey: .daysLeftOutUnread)
    }

    private static let maxZoneOffsetSec = 18 * 3_600

    private static func isValidZone(_ zone: GooseZoneRecord) -> Bool {
        guard (-maxZoneOffsetSec...maxZoneOffsetSec).contains(zone.offsetSec) else { return false }
        guard let transitions = zone.transitions else { return true }
        var previousEpoch: Int64?
        for transition in transitions {
            guard (-maxZoneOffsetSec...maxZoneOffsetSec).contains(transition.offsetSec) else { return false }
            if let prev = previousEpoch, transition.epochSec < prev {
                return false
            }
            previousEpoch = transition.epochSec
        }
        return true
    }
}

/// Availability state of a single metric's 7-day baseline in `WeekBaselinesReply`.
package enum BaselineAvailability: String, Codable, Sendable, Equatable {
    case ready
    case tooFewDays
    case notLoaded
}

/// Swift-owned 7-day baseline answer for one metric (`DC-COREDB-2113`, `DC-COREDB-3621`).
package struct MetricBaseline: Codable, Sendable, Equatable {
    package let id: String
    package let mean: Double?
    package let count: Int
    package let needed: Int
    package let availability: BaselineAvailability
    package let points: [BaselinePoint]

    package init(
        id: String,
        mean: Double?,
        count: Int,
        needed: Int,
        availability: BaselineAvailability,
        points: [BaselinePoint]
    ) {
        self.id = id
        self.mean = mean
        self.count = count
        self.needed = needed
        self.availability = availability
        self.points = points
    }

    private enum CodingKeys: String, CodingKey {
        case id
        case mean
        case count
        case needed
        case availability
        case points
    }

    package func encode(to encoder: Encoder) throws {
        var c = encoder.container(keyedBy: CodingKeys.self)
        try c.encode(id, forKey: .id)
        if let mean {
            try c.encode(mean, forKey: .mean)
        } else {
            try c.encodeNil(forKey: .mean)
        }
        try c.encode(count, forKey: .count)
        try c.encode(needed, forKey: .needed)
        try c.encode(availability, forKey: .availability)
        try c.encode(points, forKey: .points)
    }
}

/// Typed reply for `read.weekBaselines` (`DC-COREDB-3621`).
package struct WeekBaselinesReply: Codable, Sendable, Equatable {
    package let shownDay: String
    package let weekNeeded: Int
    package let baselines: [MetricBaseline]

    package init(shownDay: String, weekNeeded: Int, baselines: [MetricBaseline]) {
        self.shownDay = shownDay
        self.weekNeeded = weekNeeded
        self.baselines = baselines
    }
}

/// Computes the 7-day prior baselines (`shownDay - 7` through `shownDay - 1`) for each requested
/// `MetricSeries` under `MeanStretch` completeness rules and rest/sick exclusions (`DC-COREDB-3621`).
///
/// CONTRACT: `weekBaselines(_ request: WeekBaselinesRequest)`
/// - Requires: `request.shownDay` is a valid Gregorian civil day (`PkLocalDate`) and `request.zone` carries
///   an explicit civil offset/transition schedule (no ambient host clock or zone).
/// - Ensures:
///   1. Evaluates only dates in `[shownDay - 7, shownDay - 1]`; `shownDay` itself and out-of-window dates
///      are strictly excluded.
///   2. Deduplicates duplicate day entries deterministically (latest entry wins) and orders `points`
///      ascending by civil day.
///   3. Preserves `0.0` as a finite observation distinct from missing (`nil`), except `spo2` which requires
///      `(0, 100]` (`TrendsSnapshot.spo2`), and partitions mixed absolute/deviation `skinTemp` series to
///      match the newest reading's scale (`VitalBands.skinTempHistory`).
///   4. When `request.leavingOut == nil` (`daysLeftOutUnread == true`), emits `.notLoaded` with `mean == nil`.
///   5. Applies `MeanStretch.byHand(days: 7)` (`2`) for hand-measured body metrics and `MeanStretch.week` (`4`)
///      for daily/strap metrics, returning `weekNeeded == MeanStretch.week.daysNeeded` (`4`).
///   6. Preserves input `request.series` ordering 1-to-1 in `reply.baselines`.
package func weekBaselines(
    _ request: WeekBaselinesRequest
) async -> Swift.Result<WeekBaselinesReply, CoreStoreError> {
    _ = request.zone.pkZone
    let fromDay = request.shownDay.plusDays(-7)
    let toDay = request.shownDay.plusDays(-1)
    let fromEpoch = fromDay.epochDay
    let toEpoch = toDay.epochDay
    let weekNeeded = MeanStretch.week.daysNeeded

    let leftOutEpochs: Set<Int64>? = request.leavingOut.map { days in
        Set(days.compactMap { PkLocalDate(iso: $0)?.epochDay })
    }

    let baselines = request.series.map { series -> MetricBaseline in
        let normalizedKey = canonicalCatalogKey(for: series.id)
        let stretch: MeanStretch = MetricCatalog.measuredByHand.contains(normalizedKey)
            ? .byHand(days: 7)
            : .week
        let needed = stretch.daysNeeded

        guard let leftOutEpochs else {
            return MetricBaseline(
                id: series.id,
                mean: nil,
                count: 0,
                needed: needed,
                availability: .notLoaded,
                points: []
            )
        }

        let isSpo2 = normalizedKey == "spo2"
        let isSkinTemp = normalizedKey == "skin_temp"

        // Deduplicate all valid finite readings up through `toDay` (`shownDay - 1`) with latest-wins,
        // both to determine the newest skin-temperature scale (<= shownDay - 1, matching TrendsSnapshot.measures)
        // and to fold the `[fromDay, toDay]` window deterministically regardless of input ordering.
        var byEpochThroughEnd: [Int64: (date: PkLocalDate, value: Double)] = [:]
        for point in series.points {
            guard point.value.isFinite,
                  let date = PkLocalDate(iso: point.day),
                  date.epochDay <= toEpoch
            else { continue }
            if isSpo2 && (point.value <= 0.0 || point.value > 100.0) {
                continue
            }
            byEpochThroughEnd[date.epochDay] = (date: date, value: point.value)
        }

        let skinAnchor: Double? = isSkinTemp
            ? byEpochThroughEnd.max { $0.key < $1.key }?.value.value
            : nil

        var eligiblePoints: [BaselinePoint] = []
        eligiblePoints.reserveCapacity(7)
        for epoch in fromEpoch...toEpoch {
            guard !leftOutEpochs.contains(epoch),
                  let entry = byEpochThroughEnd[epoch]
            else { continue }
            if let skinAnchor {
                guard VitalBands.isAbsoluteSkinTemp(entry.value) == VitalBands.isAbsoluteSkinTemp(skinAnchor) else {
                    continue
                }
            }
            eligiblePoints.append(BaselinePoint(day: entry.date.description, value: entry.value))
        }

        let values = eligiblePoints.map(\.value)
        if let computedMean = stretch.mean(values) {
            return MetricBaseline(
                id: series.id,
                mean: computedMean,
                count: eligiblePoints.count,
                needed: needed,
                availability: .ready,
                points: eligiblePoints
            )
        } else {
            return MetricBaseline(
                id: series.id,
                mean: nil,
                count: eligiblePoints.count,
                needed: needed,
                availability: .tooFewDays,
                points: eligiblePoints
            )
        }
    }

    return .success(
        WeekBaselinesReply(
            shownDay: request.shownDay.description,
            weekNeeded: weekNeeded,
            baselines: baselines
        )
    )
}

private func canonicalCatalogKey(for rawId: String) -> String {
    let lowered = rawId.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    switch lowered {
    case "skintemp", "skin_temp", "skin":
        return "skin_temp"
    case "resprate", "resp_rate", "respiratory_rate", "resp":
        return "resp_rate"
    case "bodyfat", "body_fat":
        return "body_fat"
    case "leanmass", "lean_mass":
        return "lean_mass"
    default:
        return lowered
    }
}
