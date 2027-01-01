import Foundation
@testable import GooseBiohack
import Testing

// Ports of `PkD04ForecastAndTzTest` and `DoseNightTest`, plus explicit transition-table cases (R6 §1.6 H9/H10).

/// Australia/Sydney around the 2026-04-05 fall-back (+11 -> +10 at 16:00Z on Apr 4) and 2026-10-04 spring-forward
/// (+10 -> +11 at 16:00Z on Oct 3), as a fixed table so the parity does not depend on host tzdata.
private let sydneyTable = PkZone.transitions(initialOffsetSec: 39_600, [
    .init(epochSec: 1_775_318_400, offsetSec: 36_000),
    .init(epochSec: 1_791_043_200, offsetSec: 39_600),
])

/// America/Santiago-style midnight gap: clocks jump 00:00 -> 01:00 local (-04 -> -03) on 2026-09-06.
private let midnightGapTable = PkZone.transitions(initialOffsetSec: -14_400, [.init(epochSec: 1_788_667_200, offsetSec: -10_800)])

@Test func transitionTableMatchesFoundationTzdataOnSydneyDstDays() throws {
    let sydney = zone("Australia/Sydney")
    for day in [date(2026, 4, 4), date(2026, 4, 5), date(2026, 4, 6), date(2026, 10, 3), date(2026, 10, 4), date(2026, 10, 5)] {
        #expect(day.atStartOfDay(sydneyTable) == day.atStartOfDay(sydney), "\(day)")
    }
    #expect(date(2026, 4, 6).atStartOfDay(sydneyTable) - date(2026, 4, 5).atStartOfDay(sydneyTable) == 90_000)
    #expect(date(2026, 10, 5).atStartOfDay(sydneyTable) - date(2026, 10, 4).atStartOfDay(sydneyTable) == 82_800)
}

@Test func atStartOfDayOnAMidnightGapIsTheFirstValidInstant() throws {
    // java.time: the gap moves 00:00 to 01:00 local, i.e. 04:00Z.
    let gapDay = date(2026, 9, 6)
    #expect(gapDay.atStartOfDay(midnightGapTable) == 1_788_667_200)
    #expect(gapDay.plusDays(1).atStartOfDay(midnightGapTable) - gapDay.atStartOfDay(midnightGapTable) == 82_800)
    #expect(gapDay.plusDays(-1).atStartOfDay(midnightGapTable) == 1_788_667_200 - 86_400)
    // A local wall time inside an overlap takes the earlier (pre-transition) offset.
    let overlapWall = date(2026, 4, 5).epochDay * 86_400 + 2 * 3_600 + 30 * 60  // 02:30 local, seen twice
    #expect(sydneyTable.epochSec(ofLocalSeconds: overlapWall) == overlapWall - 39_600)
    #expect(PkLocalDate(epochSec: 1_788_667_199, zone: midnightGapTable) == date(2026, 9, 5))
    #expect(PkLocalDate(epochSec: 1_788_667_200, zone: midnightGapTable) == gapDay)
}

@Test func localDateIsoRoundTripAndStrictParse() throws {
    #expect(date(2026, 2, 28).plusDays(1).description == "2026-03-01")
    #expect(date(2024, 2, 28).plusDays(1).description == "2024-02-29")
    #expect(date(1969, 12, 31).epochDay == -1)
    #expect(PkLocalDate(iso: "2026-10-01") == date(2026, 10, 1))
    for bad in ["2026-10-1", "2026-13-01", "2026-02-30", "26-10-01", "2026/10/01", ""] { #expect(PkLocalDate(iso: bad) == nil, "\(bad)") }
    #expect(PkLocalDate(epochSec: -1, zone: .utc) == date(1969, 12, 31))
}

/// `day` is the 04:00 day in which the clocks change, so it is the date before the change.
private func assertDstDayMatchesExactTrapezoid(_ z: PkZone, _ day: PkLocalDate, _ expectedDurationSec: Int64) throws {
    let (dayStart, dayEnd) = DoseDueSlots.logicalDayWindow(day, zone: z)
    #expect(dayEnd - dayStart == expectedDurationSec)
    let doses = [try dose("d_prev", "caffeine", 100, .mg, day.plusDays(-1).at(20, 0, z)),
                 try dose("d_cur", "caffeine", 120, .mg, day.at(8, 0, z))]
    let overlay = try PkForecast.evaluateBiometricOverlay(compound: PkCompoundCatalog.caffeine, confirmedDoses: doses, dailyRhrBpm: [:],
                                                         dailyHrvMs: [:], windowStartDayIso: day.description,
                                                         windowEndDayIso: day.description, zone: z)
    #expect(overlay.days.count == 1)
    var grid = [dayStart]
    var t = dayStart + 4 * 3_600
    while t < dayEnd { grid.append(t); t += 4 * 3_600 }
    grid.append(dayEnd)
    for i in 1..<grid.count { #expect(grid[i] > grid[i - 1]) }
    let central = try PkSolver.evaluateSuperpositionSeries(resolveAll(PkCompoundCatalog.caffeine, doses), grid).central
    var area = 0.0
    for k in 0..<(central.count - 1) { area += 0.5 * (central[k] + central[k + 1]) * Double(grid[k + 1] - grid[k]) }
    let expectedMean = area / Double(expectedDurationSec)
    #expect(near(overlay.days[0].pkMeanCanonical, expectedMean, 1e-9))
    // H10: the overlay uses the real 23 h / 25 h day, never a fixed 86,400 s denominator.
    #expect(abs(expectedMean - area / 86_400.0) > 1e-3)
}

@Test func biometricOverlayWeightsDstDaysByTheirRealLength() throws {
    let ny = zone("America/New_York"), london = zone("Europe/London")
    try assertDstDayMatchesExactTrapezoid(ny, date(2026, 3, 7), 82_800)
    try assertDstDayMatchesExactTrapezoid(ny, date(2026, 10, 31), 90_000)
    try assertDstDayMatchesExactTrapezoid(london, date(2026, 3, 28), 82_800)
    try assertDstDayMatchesExactTrapezoid(london, date(2026, 10, 24), 90_000)
    // The same through a fixed transition table and a midnight-gap table.
    try assertDstDayMatchesExactTrapezoid(sydneyTable, date(2026, 4, 4), 90_000)
    try assertDstDayMatchesExactTrapezoid(sydneyTable, date(2026, 10, 3), 82_800)
    try assertDstDayMatchesExactTrapezoid(midnightGapTable, date(2026, 9, 5), 82_800)
}

@Test func plannedDosesKeepTheirWallClockAcrossDstAndOnlyTheLegacyTailDrifts() throws {
    // A 14-day horizon starting the day before a DST change is 14 * 86,400 s long, an hour past 14 civil days.
    let ny = zone("America/New_York")
    let asOf = date(2026, 3, 7).atStartOfDay(ny)
    let schedule = try DoseSchedule(id: "s", compoundId: "caffeine", startEpochSec: asOf,
                                    steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 14)])
    let tail = try #require(try PkForecast.projectAdherentTail(compound: PkCompoundCatalog.caffeine, confirmedDoses: [], schedule: schedule,
                                                               asOfEpochSec: asOf, horizonDays: 14, zone: ny))
    #expect(tail.endEpochSec - tail.startEpochSec == 14 * 86_400)
    #expect(tail.plannedDoseEpochsSec == (1...14).map { date(2026, 3, 7).plusDays($0).atStartOfDay(ny) })
    // Negative control: the frozen fixed-step tail lands an hour late on every day after the change.
    let legacy = try #require(try PkForecast.legacyFixedStepAdherentTail(
        compound: PkCompoundCatalog.caffeine, confirmedDoses: [], schedule: schedule, asOfEpochSec: asOf, horizonDays: 14))
    #expect(legacy.plannedDoseEpochsSec.allSatisfy { ($0 - asOf) % 86_400 == 0 })
    #expect(legacy.plannedDoseEpochsSec != tail.plannedDoseEpochsSec)
    #expect(date(2026, 3, 21).atStartOfDay(ny) - asOf == 14 * 86_400 - 3_600)
}

@Test func overlayAnchorsFirstDoseAndStepMarkersToTheLocalZone() throws {
    let london = zone("Europe/London")
    let d1 = Int64(1_781_494_200)  // 2026-06-15T03:30:00Z = 04:30 BST: 15 June there, and still the 14th on a clock in UTC
    let d2 = d1 + 7 * 86_400
    let o = try PkEngine.evaluateBiometricOverlay(
        compound: PkCompoundCatalog.semaglutideSC,
        confirmedDoses: [dose("s1", "semaglutide_sc", 0.25, .mg, d1), dose("s2", "semaglutide_sc", 0.5, .mg, d2)],
        dailyRhrBpm: ["2026-06-14": 52, "2026-06-15": 56, "2026-06-22": 58], dailyHrvMs: [:],
        windowStartDayIso: "2026-06-14", windowEndDayIso: "2026-06-23", zone: london)
    #expect(near(o.preStartBaselineRhrBpm ?? .nan, 52, 1e-6))
    #expect(o.days.first { $0.dayIso == "2026-06-21" }?.titrationStepLabel == nil)
    #expect(o.days.first { $0.dayIso == "2026-06-22" }?.titrationStepLabel == "0.25 mg → 0.5 mg")
}

/// A dose at 01:00 is of the evening before, on the chart as in every list, and so is the level it makes.
@Test func overlayPutsADoseAfterMidnightOnTheEveningBefore() throws {
    let day = date(2026, 6, 14)
    let o = try PkEngine.evaluateBiometricOverlay(
        compound: PkCompoundCatalog.semaglutideSC,
        confirmedDoses: [dose("s1", "semaglutide_sc", 0.25, .mg, day.plusDays(-6).at(1, 0, .utc)), dose("s2", "semaglutide_sc", 0.5, .mg, day.plusDays(1).at(1, 0, .utc))],
        dailyRhrBpm: [:], dailyHrvMs: [:], windowStartDayIso: day.plusDays(-8).description, windowEndDayIso: day.plusDays(1).description, zone: .utc)
    #expect(o.days.filter { $0.titrationStepLabel != nil }.map(\.dayIso) == [day.description])
    #expect(o.days.first { $0.pkPeakCanonical > 0 }?.dayIso == day.plusDays(-7).description)
}

@Test func overlayIgnoresUnscheduledAcuteFluctuations() throws {
    let d1 = date(2026, 10, 1), d2 = date(2026, 10, 2), d3 = date(2026, 10, 3)
    let acute = try PkEngine.evaluateBiometricOverlay(
        compound: PkCompoundCatalog.caffeine,
        confirmedDoses: [dose("c1", "caffeine", 100, .mg, d1.at(8, 0, .utc)), dose("c2", "caffeine", 200, .mg, d2.at(8, 0, .utc)),
                         dose("c3", "caffeine", 50, .mg, d3.at(8, 0, .utc))],
        dailyRhrBpm: [:], dailyHrvMs: [:], windowStartDayIso: d1.description, windowEndDayIso: d3.description, zone: .utc)
    #expect(acute.days.allSatisfy { $0.titrationStepLabel == nil })
    let scheduled = try PkEngine.evaluateBiometricOverlay(
        compound: PkCompoundCatalog.caffeine,
        confirmedDoses: [dose("cs1", "caffeine", 100, .mg, d1.at(8, 0, .utc), scheduleId: "sched_caf"),
                         dose("cs2", "caffeine", 200, .mg, d2.at(8, 0, .utc), scheduleId: "sched_caf")],
        dailyRhrBpm: [:], dailyHrvMs: [:], windowStartDayIso: d1.description, windowEndDayIso: d2.description, zone: .utc)
    #expect(scheduled.days.first { $0.dayIso == d2.description }?.titrationStepLabel == "100 mg → 200 mg")
}

@Test func westwardShiftUsesTheCaptureOffsetForDayAttribution() throws {
    let deviceWest = PkZone.fixed(offsetSec: -8 * 3_600)
    let d1 = date(2026, 10, 10), d2 = date(2026, 10, 17)
    let ev1 = try DoseEvent("tz_w1", "semaglutide_sc", PkCompoundCatalog.semaglutideSC.name, 0.25, d1.at(6, 0, .utc), 165,
                            doseAmount: 0.25, doseUnit: .mg, utcOffsetSeconds: 0).toPkDoseInput()
    let ev2 = try DoseEvent("tz_w2", "semaglutide_sc", PkCompoundCatalog.semaglutideSC.name, 0.5, d2.at(6, 0, .utc), 165,
                            doseAmount: 0.5, doseUnit: .mg, utcOffsetSeconds: 0).toPkDoseInput()
    #expect(ev1.utcOffsetSeconds == 0 && ev1.captureZoneOr(deviceWest) == .fixed(offsetSec: 0))
    let o = try PkEngine.evaluateBiometricOverlay(compound: PkCompoundCatalog.semaglutideSC, confirmedDoses: [ev1, ev2],
                                                  dailyRhrBpm: [d1.plusDays(-1).description: 58, d2.description: 61], dailyHrvMs: [:],
                                                  windowStartDayIso: d1.plusDays(-2).description, windowEndDayIso: d2.description,
                                                  zone: deviceWest)
    #expect(o.days.first { $0.dayIso == d2.plusDays(-1).description }?.titrationStepLabel == nil)
    #expect(o.days.first { $0.dayIso == d2.description }?.titrationStepLabel == "0.25 mg → 0.5 mg")
    #expect(near(o.preStartBaselineRhrBpm ?? .nan, 58, 1e-6))
    #expect(near(o.days.first { $0.dayIso == d1.plusDays(-2).description }?.pkPeakCanonical ?? .nan, 0, 1e-6))
}

private let perth = zone("Australia/Perth")
private func at(_ y: Int, _ m: Int, _ d: Int, _ h: Int, _ min: Int, _ z: PkZone = perth) -> Int64 { date(y, m, d).at(h, min, z) }

@Test func doseNightNamesTheNightByItsLocalWakeDate() {
    #expect(DoseNight.wakeDate(takenAtEpochSec: at(2026, 11, 29, 2, 0), zone: perth) == date(2026, 11, 29))
    #expect(DoseNight.eveningDate(takenAtEpochSec: at(2026, 11, 29, 2, 0), zone: perth) == date(2026, 11, 28))
    #expect(DoseNight.wakeDate(takenAtEpochSec: at(2026, 11, 28, 23, 0), zone: perth) == date(2026, 11, 29))
    #expect(DoseNight.wakeDate(takenAtEpochSec: at(2026, 11, 29, 10, 0), zone: perth) == date(2026, 11, 30))
    #expect(DoseNight.wakeDate(takenAtEpochSec: at(2026, 11, 29, 5, 0), zone: perth) == date(2026, 11, 30))
    #expect(DoseNight.wakeDate(takenAtEpochSec: at(2026, 11, 29, 4, 59), zone: perth) == date(2026, 11, 29))
    let before = DoseNight.wakeDate(takenAtEpochSec: at(2026, 12, 6, 23, 55), zone: perth)
    #expect(before == date(2026, 12, 7) && before == DoseNight.wakeDate(takenAtEpochSec: at(2026, 12, 7, 0, 5), zone: perth))
    let berlin = zone("Europe/Berlin")
    let doseEpoch = at(2026, 10, 25, 10, 0, berlin)
    #expect(DoseNight.wakeDate(takenAtEpochSec: doseEpoch, zone: berlin) == date(2026, 10, 26))
    #expect(DoseNight.wakeDate(takenAtEpochSec: doseEpoch, zone: zone("America/Los_Angeles")) == date(2026, 10, 25))
}
