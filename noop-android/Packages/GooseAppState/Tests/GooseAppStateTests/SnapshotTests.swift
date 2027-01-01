import Foundation
@testable import GooseAppState
import GooseBiohack
import Testing

// The five screen snapshots built from the R6-02a demo-scale scenario (20 compounds × 21 days): shape, the contract each
// screen promises, the Core* projections Android receives (HONEST-FLOOR), and bit-exact JSON round trips.

private let demo = GooseDemoScenario()

private func roundTrip<T: Codable & Equatable>(_ value: T) throws -> (T, Data) {
    let encoder = JSONEncoder()
    encoder.outputFormatting = .withoutEscapingSlashes
    encoder.nonConformingFloatEncodingStrategy = .convertToString(positiveInfinity: "Infinity", negativeInfinity: "-Infinity", nan: "NaN")
    let decoder = JSONDecoder()
    decoder.nonConformingFloatDecodingStrategy = .convertFromString(positiveInfinity: "Infinity", negativeInfinity: "-Infinity", nan: "NaN")
    let data = try encoder.encode(value)
    return (try decoder.decode(T.self, from: data), data)
}

@Test func float32Base64IsLittleEndianAndBitExact() throws {
    #expect(Float32Base64.encode([1.0]) == "AACAPw==")  // 0x3F800000 as bytes 00 00 80 3F
    #expect(Float32Base64.encode([]) == "")
    let tricky: [Float] = [0, -0.0, .infinity, -.infinity, .leastNonzeroMagnitude, .greatestFiniteMagnitude, 1.0 / 3.0,
                           Float(bitPattern: 0x7FC0_1234), Float(bitPattern: 0xFFA0_0001), -123.456]
    let decoded = try Float32Base64.decode(Float32Base64.encode(tricky))
    #expect(decoded.map(\.bitPattern) == tricky.map(\.bitPattern))
    #expect(try Float32Base64.decode("AACAPw==") == [1.0])
    #expect(throws: Float32Base64.DecodeError.byteCountNotMultipleOfFour(3)) { try Float32Base64.decode("AACA") }
    #expect(throws: Float32Base64.DecodeError.notBase64) { try Float32Base64.decode("not base64!") }
    let samples = Float32Samples(tricky)
    let (back, data) = try roundTrip(samples)
    #expect(back == samples)
    #expect(String(decoding: data, as: UTF8.self) == "\"\(Float32Base64.encode(tricky))\"")
}

@Test func todaySnapshotCarriesTheStreamContract() throws {
    // Places in an order the builder would not reach by itself, so a slot worked out from anything else fails.
    let places = GooseCompoundPlaces.withoutStore(demo.today.doses.map(\.compoundId)).mapValues { 15 - $0 }
    var inputs = demo.today
    inputs.compoundPlaces = places
    let today = try TodaySnapshot.build(inputs)
    #expect(today.dayIso == "2026-11-20")
    #expect(today.sampleCount == 512)
    #expect(today.channels.count == TodaySnapshot.maxChannels)
    for c in today.channels {
        #expect(c.samples.count == 512 && c.rawCanonicalSamples.count == 512)
        #expect(c.slot == places[c.compoundId])
        #expect(c.samples.values.allSatisfy { $0 >= 0 && $0 <= 1.5 })
        #expect(c.peakInHistoryCanonical > 0)
        #expect(!c.displayUnitLabel.isEmpty)
    }
    #expect(Set(today.channels.map(\.compoundId)).count == today.channels.count)
    #expect(today.milestones.map(\.kind) == [.now, .bed, .nadir, .wake])
    #expect(today.bedtimeEpochSec == demo.today.plannedBedtimeEpochSec)
    #expect(today.caffeine.activeNowMg > 0 && today.caffeine.atBedtimeMg > 0)
    #expect(today.caffeine.atBedtimeMg < today.caffeine.activeNowMg)
    #expect(today.momentum.streakDays >= 1 && today.momentum.metLast7 <= 7)
    #expect(today.dueCheckIns.map(\.compoundId) == ["magnesium_glycinate"] && today.dueCounts == DueCounts([.overdue]))
    for c in today.dueCheckIns {
        // Every slot is named by the day it falls on.
        let own = DoseDueSlots.logicalDay(nowSec: c.scheduledEpochSec, zone: inputs.zone.pkZone).description
        #expect(c.slotKey == "sched:\(c.scheduleId):\(own)" && (c.isWeeklyOrMultiDay || own == "2026-11-20"))
    }
    #expect(today.dueCheckIns.map(\.scheduledEpochSec) == today.dueCheckIns.map(\.scheduledEpochSec).sorted())
    // D38 B3: the twin's lists come in declaration order.
    #expect(today.twin.unlockedProps.map(\.prop) == TwinPropId.allCases.filter { p in today.twin.unlockedProps.contains { $0.prop == p } })
    #expect(today.twin.landmarks.map(\.id) == PondLandmarkId.allCases)
    #expect(today.twin.level >= 1)
    // Deterministic: the same inputs build the same snapshot.
    #expect(try TodaySnapshot.build(inputs) == today)
}

private func withACurve(_ doses: [GooseDoseRecord]) -> Set<String> {
    let compounds = GooseCompoundResolver()
    return Set(doses.compactMap { compounds.spec($0.compoundId) }.filter(GoosePkSampling.isDrawn).map(\.id))
}

/// Pages count the lanes of the overlay and list them, so a cut there is a wrong number. Today samples twelve and names the rest.
@Test func noListLeavesOutTheThirteenthCompound() throws {
    let input = demo.substances, all = withACurve(input.doses)
    #expect(all.count > 12)
    // The compounds without a curve come first here. They take no place of one that has a curve.
    let ids = PkOverlaySnapshot.compoundIds(input).sorted { !all.contains($0) && all.contains($1) }
    let overlay = try PkOverlaySnapshot.build(input, startEpochSec: input.riverStartEpochSec, endEpochSec: input.riverEndEpochSec, compoundIds: ids)
    #expect(Set(overlay.lanes.map(\.compoundId)) == all && overlay.lanes.count == all.count)

    let today = try TodaySnapshot.answer(demo.today)
    #expect(today.snapshot.channels.count == TodaySnapshot.maxChannels && !today.moreChannelIds.isEmpty)
    #expect(Set(today.moreChannelIds).isDisjoint(with: today.snapshot.channels.map(\.compoundId)))
    let core = CoreTodaySnapshot(today, onBoard: .none)
    #expect(core.moreChannelIds == today.moreChannelIds)
    #expect(CoreTodaySnapshot(TodaySnapshot.Answer(snapshot: today.snapshot, moreChannelIds: [], bedtimeAssumed: nil, weightAssumed: nil), onBoard: .none)
        .moreChannelIds == nil)
}

@Test func todayCorePayloadFitsTheCeilingAndRoundTrips() throws {
    let answer = try TodaySnapshot.answer(demo.today), today = answer.snapshot
    let core = CoreTodaySnapshot(answer, onBoard: try GooseOnBoard.on(today, demo.today))
    let (back, data) = try roundTrip(core)
    #expect(back == core)
    #expect(core.doseMarks == today.doseMarks)
    #expect(data.count <= 98_304, "goose.todayCore payload \(data.count) B > today_snapshot_max_bytes")
    let json = String(decoding: data, as: UTF8.self)
    #expect(!json.contains("#"))  // slots, never colours
    #expect(core.channels.map(\.rawCanonicalSamples) == today.channels.map(\.rawCanonicalSamples))
    let (fullBack, _) = try roundTrip(today)
    #expect(fullBack == today)
}

@Test func todayStreamChannelsUseTheEngineAtTheStreamEpochs() throws {
    let today = try TodaySnapshot.build(demo.today)
    // The dial's window is the `04:00` biological day the snapshot derived, never a window the caller chose.
    let windowStart = today.streamWindowStartEpochSec
    let span = today.streamWindowEndEpochSec - windowStart
    let epochs = GoosePkSampling.sampleEpochs(start: windowStart, span: span)
    #expect(span == 86_400 && epochs[1] - epochs[0] == 169 && epochs[511] == windowStart + 86_400)
    let caffeine = try #require(today.channels.first { $0.compoundId == "caffeine" })
    let lookback = GoosePkSampling.lookbackStart(PkCompoundCatalog.caffeine, windowStart: windowStart)
    let doses = try demo.today.doses.filter { $0.compoundId == "caffeine" }.map { try $0.pkInput() }
        .filter { $0.takenAtEpochSec >= lookback && $0.takenAtEpochSec <= windowStart + 86_400 }
    for i in [0, 100, 337, 511] {
        guard case .systemicMass(let c) = try PkEngine.evaluateCurve(compound: PkCompoundCatalog.caffeine, doses: doses,
                                                                     startEpochSec: epochs[i], endEpochSec: epochs[i], stepSec: 1,
                                                                     mealEpochsSec: demo.today.mealEpochsSec) else { throw GooseSnapshotError.invalid("curve") }
        #expect(caffeine.rawCanonicalSamples.values[i] == Float(c.points[0].centralCanonical))
    }
}

@Test func substancesSnapshotRiversForecastsAndOverlaps() throws {
    let answer = try SubstancesSnapshot.answer(demo.substances), s = answer.snapshot, onBoard = answer.onBoard
    #expect(s.rivers.count >= 12)
    #expect(s.rivers.allSatisfy { $0.centralSamples.count == 512 && $0.totalSamples.count == 512 && $0.peakCanonical > 0 })
    #expect(s.rivers.allSatisfy { r in zip(r.centralSamples.values, r.totalSamples.values).allSatisfy { $0 <= $1 * 1.000_001 + 1e-6 } })
    #expect(!s.onBoard.isEmpty && s.onBoardMassTotalMg > 0)
    // The rows are the compounds that are on board, and no others.
    #expect(Set(s.onBoard.map(\.compoundId)) == Set(onBoard.compoundIds) && s.onBoard.count == onBoard.count)
    // `projectAdherentTail` forecasts first-order (Bateman / bimodal) compounds only.
    let firstOrder = demo.substances.schedules.filter {
        switch PkCompoundCatalog.findByIdOrAlias($0.compoundId)?.model { case .bateman1Comp?, .bimodalRelease?: true; default: false }
    }
    #expect(s.forecasts.map(\.scheduleId) == firstOrder.map(\.id))
    #expect(firstOrder.count >= 3)
    for f in s.forecasts {
        #expect(f.centralSamples.count > 0)
        #expect(f.plannedDoseEpochsSec.allSatisfy { $0 > demo.substances.nowEpochSec })
    }
    #expect(!s.overlaps.isEmpty)
    let core = CoreSubstancesSnapshot(answer)
    let (back, _) = try roundTrip(core)
    #expect(back == core)
    #expect(core.overlaps.map(\.headline) == s.overlaps.map(\.headline))
    #expect(core.overlaps.map(\.detail) == s.overlaps.map(\.detail))
    #expect(core.overlaps.map(\.citation) == s.overlaps.map(\.citation))
    #expect(core.onBoard.map(\.displayUnitLabel) == s.onBoard.map(\.displayUnitLabel))
    #expect(core.onBoard.map(\.halfLifeHours) == s.onBoard.map(\.halfLifeHours))
    #expect(core.onBoard.map(\.fractionRemainingInOneHour) == s.onBoard.map(\.fractionRemainingInOneHour))
    #expect(try roundTrip(s).0 == s)
}

@Test func doseDetailTabsKeepInputOrderAndCarryTheStats() throws {
    let d = try DoseDetailSnapshot.build(demo.doseDetail)
    #expect(d.tabs.map(\.metricKey) == ["hrv", "rhr", "sleep"])  // D37 B6: ordered, never dictionary order
    #expect(d.tabs.allSatisfy { $0.nWith == 45 && $0.nWithout == 45 && $0.powered })
    #expect(d.tabs.allSatisfy { ($0.holmP ?? 0) >= ($0.rawP ?? 1) })
    let kde = try #require(d.kde)
    #expect(kde.grid.count == 128 && kde.densityWith.count == 128 && kde.densityWithout.count == 128)
    #expect(kde.grid.values == kde.grid.values.sorted())
    #expect(!d.impact.isEmpty)
    #expect(d.byAdjustedP.count == d.impact.compactMap(\.pValue).count + d.tabs.compactMap(\.rawP).count)
    // Three nights without the dose say nothing of chance: no p-value, no curve, and no such number among the corrected ones.
    var short = demo.doseDetail
    short.doseTaken = short.doseTaken.indices.map { $0 >= 3 }
    let few = try DoseDetailSnapshot.build(short)
    #expect(few.tabs.allSatisfy { $0.nWithout <= 3 && !$0.powered && $0.rawP == nil && $0.holmP == nil } && few.tabs.count == 3)
    #expect(few.kde == nil && few.byAdjustedP.count == few.impact.compactMap(\.pValue).count)
    // Reordering the tabs reorders the output, nothing else.
    var swapped = demo.doseDetail
    swapped.outcomes.reverse()
    #expect(try DoseDetailSnapshot.build(swapped).tabs.map(\.metricKey) == ["sleep", "rhr", "hrv"])
    let core = CoreDoseDetailSnapshot(d)
    #expect(try roundTrip(core).0 == core)
    #expect(try roundTrip(d).0 == d)
}

@Test func foodDaySnapshotFluxDerivedDosesAndTotals() throws {
    let f = try FoodDaySnapshot.build(demo.foodDay)
    #expect(f.intakeKcalPerHour.count == 512 && f.burnKcalPerHour.count == 512)
    #expect(f.macroRows.count == 6)
    #expect(abs(f.totals.kcal - demo.foodDay.entries.reduce(0) { $0 + $1.kcal }) < 1e-9)
    #expect(f.intakeKcalPerHour.values[0] == 0)  // nothing eaten before the first entry of the day
    #expect(f.burnKcalPerHour.values.allSatisfy { $0 >= 70 })  // 1,680 kcal/day resting = 70 kcal/h
    #expect(Set(f.derived.map(\.compoundId)) == ["caffeine", "ethanol"])
    #expect(f.derived.allSatisfy { $0.canonicalSamples.count == 512 && ($0.canonicalSamples.values.max() ?? 0) > 0 })
    // The intake kernel integrates back to the energy eaten (less the tail still to come at midnight).
    let stepHours = 86_400.0 / 511.0 / 3_600.0
    let released = f.intakeKcalPerHour.values.reduce(0) { $0 + Double($1) } * stepHours
    let macroKcal = demo.foodDay.entries.reduce(0.0) { $0 + $1.carbsG * 4 + $1.proteinG * 4 + $1.fatG * 9 }
    #expect(released > 0.7 * macroKcal && released < 1.01 * macroKcal)
    #expect(try roundTrip(f).0 == f)
}

@Test func trendsSnapshotSeriesSummariesAndOverlays() throws {
    let t = try TrendsSnapshot.build(demo.trends)
    #expect(t.series.count == GooseTrendMetric.allCases.count * 2)
    let hrv90 = try #require(t.series.first { $0.metric == .hrv && $0.days == 90 })
    #expect(hrv90.values.count == 90 && hrv90.rolling7.count == 90)
    #expect(hrv90.startDayIso == "2026-08-23")
    #expect(hrv90.values.values.filter(\.isNaN).count == 7)  // k % 13 == 5 has no HRV
    #expect(hrv90.rolling7.values.map(\.isNaN) == (0..<90).map { $0 < 3 })  // the week of the first three days has under four
    let rhr21 = try #require(t.series.first { $0.metric == .restingHr && $0.days == 21 })
    let tail = demo.trends.days.suffix(21).map { Float($0.restingHrBpm!) }
    #expect(rhr21.values.values == tail)
    #expect(t.summaries.allSatisfy { $0.last7Count <= 7 })
    // Every compound the demo doses that has a curve, both windows, also the thirteenth and those after it.
    let drawn = Set(t.overlays.map(\.compoundId))
    #expect(drawn == withACurve(demo.trends.doses) && drawn.count > 12)
    #expect(t.overlays.count == drawn.count * 2, "\(drawn.sorted())")
    #expect(t.overlays.allSatisfy { $0.pkMeanCanonical.count == $0.days })
    #expect(try roundTrip(t).0 == t)
}
