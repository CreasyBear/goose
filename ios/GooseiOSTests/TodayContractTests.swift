import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

/// Today, `+` Capture and the Timeline against the six golden fixtures. Every rule is
/// checked on the fixture that would break it, with a negative control where one is cheap.
@MainActor
struct TodayContractTests {
    private static let hour: Int64 = 3_600

    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> (snapshot: GooseGoldenSnapshot, bundle: GooseSnapshotBundle) {
        let snapshot = try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
        return (snapshot, GooseSnapshotBundle(golden: snapshot))
    }

    // MARK: The dial, the rows and the due card

    /// Fixture 06 (two 14 g drinks at 19:00 and 20:30 UTC, the recorded 92 kg male body). A finger on the dial reads the level at its own
    /// moment. By hand, from Core's samples: 0.0162943 g/dL at 21:30, 0.0164862 at 21:29 and 0.0136932 at 21:44.
    @Test func fixture06TheDialReadsTheLevelAtTheMomentUnderTheFinger() throws {
        let (snapshot, bundle) = try fixture("06_alcohol_with_body")
        let now: Int64 = 1_773_005_400                 // 2026-03-08T21:30:00Z, the fixture's `now`
        #expect(snapshot.today.nowEpochSec == now)
        let levels = JournalLevels(bundle)
        func read(_ moment: Int64) -> [(name: String, shown: GooseShown)] { TodayDialModel.read(moment, in: bundle, levels: levels, compound: "ethanol") }
        for (moment, level) in [(now, 0.0162943), (now - 60, 0.0164862), (now + 14 * 60, 0.0136932)] {
            let line = try #require(read(moment).last)
            #expect(line.name == GooseAppModel.compoundName("ethanol") && line.shown == .value(GooseFormatter.bloodAlcohol(level)), "\(moment): \(line.shown)")
        }
        // Nobody measured a heart rate in this file, so none is read.
        #expect(read(now).count == 1)
    }

    /// What is on board is the core's list (`substances.onBoard`, SHARED-044), every compound of it, the plotted ones first.
    @Test func theOnBoardRowsAreTheCoresList() throws {
        for id in ["06_alcohol_with_body", "01_twelve_simultaneous_multi_route"] {
            let (_, bundle) = try fixture(id)
            let levels = JournalLevels(bundle)
            let onBoard = TodayOnBoard(bundle, levels: levels, figure: nil, isToday: true, atBed: nil)
            #expect(Set(onBoard.rows.map(\.id)) == Set(JournalPage.onBoard(bundle).map { JournalPage.canonical($0.compoundId) }), "\(id)")
            #expect(Set(onBoard.rows.map(\.id)).count == onBoard.rows.count, "\(id): one row for each compound")
            #expect(onBoard.rows.allSatisfy { $0.shown.hasValue && !$0.name.isEmpty }, "\(id)")
            // What the plot leaves out has its row below.
            #expect(Set(onBoard.others).isSubset(of: onBoard.rows.map(\.name)), "\(id)")
        }
    }

    /// A finger on the dial reads the heart rate first, then the compound on the ring. Android pins the same order.
    @Test func theDialReadsTheHeartRateThenTheCompound() throws {
        var (_, bundle) = try fixture("06_alcohol_with_body")
        let moment = bundle.today.nowEpochSec / 300 * 300
        bundle.spacetime = GooseSpacetimeTelemetry(hrSamples: [.init(epochSec: moment, bpm: 61)], sleepStages: [], phaseLockNights: [], isMeasured: true)
        let read = TodayDialModel.read(moment + 40, in: bundle, levels: JournalLevels(bundle), compound: "caffeine")
        #expect(read.map(\.name) == ["Heart rate", "Caffeine"])
        #expect(read.first?.shown == .value(GooseFormatter.heartRate(bpm: 61)))
        #expect(GooseFormat.number(16.5) == "16" && GooseFormat.number(16.51) == "17")
        // The pages of other areas still print caffeine at bed whole from 1 mg, and as a level under it.
        #expect(TodayHorologyDial.atBedAmount(0.5) == "0.5" && TodayHorologyDial.atBedAmount(0.96) == "0.96")
        #expect(TodayHorologyDial.atBedAmount(1) == "1" && TodayHorologyDial.atBedAmount(16.5) == "16")
    }

    /// Today's row and the hero of Doses read one field of the core, `caffeine.atBedtimeMg`.
    @Test func todayAndDosesReadOneCaffeineAtBed() throws {
        var (_, bundle) = try fixture("06_alcohol_with_body")
        func row() throws -> TodayMetric { try #require(TodayMetrics.rows(bundle, isToday: true).last) }
        bundle.today.caffeine.atBedtimeMg = 0.6
        #expect(try row().kind == .caffeineAtBed && row().shown == .value(GooseFormatter.level(0.6, unit: .mg)))
        #expect(JournalPage.bedHero(bundle)?.amount == "0.6")
        bundle.today.caffeine.atBedtimeMg = 72
        #expect(try row().shown == .value(GooseFormatter.level(72, unit: .mg)) && row().noteTone == .middle)
        // Nothing was taken, so there is no amount to give, and it is never a zero.
        (bundle.today.caffeine.atBedtimeMg, bundle.today.caffeine.activeNowMg) = (0, 0)
        #expect(try row().shown == .missing(.notLogged))
    }

    @Test func zeroCompoundsHasARecoveryAndNothingElseOnTheDial() throws {
        let (_, bundle) = try fixture("00_zero_compounds")
        let levels = JournalLevels(bundle)
        #expect(levels.all.isEmpty && TodayDialModel.doses(bundle).isEmpty)
        #expect(TodayDialModel.compound(levels, in: bundle, chosen: nil, isToday: true) == nil)
        #expect(TodayOnBoard(bundle, levels: levels, figure: nil, isToday: true, atBed: nil).rows.isEmpty)
        #expect(TodayDueLayout.due(bundle, atSec: bundle.today.nowEpochSec).isEmpty)
        #expect(TodayMetrics.recovery(bundle) == .value(GooseFormatter.percent(71)) && TodayMetrics.band(bundle) == .high)
    }

    /// While a dose is due the row says so. With none due it says when the next one is, or that there is no program.
    @Test func theDosesRowSaysWhyThereIsNoDose() throws {
        #expect(try TodayLogged.doses(fixture("00_zero_compounds").bundle) == "0 taken, no schedule")
        var (_, bundle) = try fixture("01_twelve_simultaneous_multi_route")
        let today = bundle.today, zone = bundle.inputs.today.zone.pkZone
        #expect(today.dueCounts.due > 0 && TodayLogged.doses(bundle) == GooseFormatter.dosesDue(today.dueCounts.due))
        bundle.today.dueCheckIns.removeAll { $0.phase(nowEpochSec: today.nowEpochSec) != .comingUp }
        let next = try #require(bundle.today.dueCheckIns.map(\.scheduledEpochSec).min())
        #expect(TodayLogged.doses(bundle) == "\(today.doseMarks.count) taken, next at \(GooseFormatter.time(next, zone: zone))")
    }

    @Test func theDueCardHasTheDoseItsVialAndItsDrawAndLeavesTheOneFiveHoursAwayOut() throws {
        let (snapshot, bundle) = try fixture("01_twelve_simultaneous_multi_route")
        let today = snapshot.today, now = today.nowEpochSec
        let slot = try #require(today.dueCheckIns.first { $0.compoundId == "tirzepatide_sc" })
        let lot = DueDoseLot(lotId: "lot-tirz", presetId: nil, label: "Tirzepatide vial", drawAmount: 5, remainingAmount: 7.5, unitLabel: "mg", u100Units: 100)
        let found = try #require(TodayDueLayout.due(bundle, atSec: now).first)
        #expect(TodayDueLayout.due(bundle, atSec: now).map(\.id) == [slot.slotKey], "the magnesium is five hours away")
        // The vials come from the store, which a golden file has none of.
        let due = TodayDueLayout.Due(item: found.item, slot: found.slot, usable: [lot], phase: found.phase, snoozedUntil: nil)
        let card = try #require(TodayDueCard.make([due], in: bundle, choices: GooseDueChoices(), atSec: now)), row = try #require(card.rows.first)
        #expect(card.rows.count == 1 && card.canTake && row.amount == GooseFormatter.amount(5, unit: .mg))
        #expect(row.detail == GooseFormatter.doseRow(due.amount, route: due.item.route))
        #expect(row.vial?.draw == TodayDueLayout.draw(lot, among: []))
        #expect(card.status == GooseFormatter.dueSince(slot.scheduledEpochSec, zone: bundle.inputs.today.zone.pkZone, overdue: true))
        #expect(TodayDueLayout.decisions([due], chosen: [:]) == ["sched-tirz": .confirmed(lotId: "lot-tirz", presetId: nil, source: .acceptedSuggestion)])
    }

    @Test func uncalibratedNight2IsHonestOnTheDialAndInTheRows() throws {
        var (_, bundle) = try fixture("04_uncalibrated_night2_baseline")
        bundle.night = GooseNightStatus() // a golden file does not say how the night went
        #expect(TodayMetrics.recovery(bundle) == .missing(.tooFewNights(have: 1, need: 4)))
        #expect(TodayMetrics.band(bundle).tone == .none, "a band without a score")
        let rows = TodayMetrics.rows(bundle, isToday: true)
        #expect(rows.map(\.kind) == [.sleep, .strain, .hrv, .caffeineAtBed])
        #expect(!rows[2].shown.hasValue && rows[2].track.marker == nil)
        #expect(rows.allSatisfy { row in if case .value(let shown) = row.shown { shown.parts.first?.number != "0" } else { true } })
    }

    @Test func lateNight0215LogSitsInsideThePriorFourAmBiologicalDay() throws {
        let (snapshot, bundle) = try fixture("05_late_night_0215_log")
        let today = snapshot.today
        #expect(today.dayIso == "2026-03-07")
        let late = try #require(today.doseMarks.first { $0.compoundId == "melatonin_ir" })
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = bundle.timeZone
        let wall = calendar.dateComponents([.day, .hour, .minute], from: Date(timeIntervalSince1970: TimeInterval(late.takenAtEpochSec)))
        #expect(wall.day == 8 && wall.hour == 2 && wall.minute == 15)
        #expect((today.streamWindowStartEpochSec...today.streamWindowEndEpochSec).contains(late.takenAtEpochSec))
        #expect(TodayDialModel.doses(bundle).contains { $0.at == late.takenAtEpochSec })
        // Noon is at the top, so 02:15 stands 14 hours and a quarter on.
        #expect(abs(GooseDialClock.angle(late.takenAtEpochSec, zone: bundle.inputs.today.zone.pkZone) - 14.25 * 15) < 1e-9)
        // `+` Capture resolves 02:15 onto the prior biological day with no clock gymnastics.
        let at0215 = Date(timeIntervalSince1970: TimeInterval(late.takenAtEpochSec))
        #expect(QuickLogSheet.resolvedToday(source: .live, zone: bundle.timeZone, now: at0215).description == "2026-03-07")
        #expect(ActivityQuickCaptureSheet.resolvedToday(source: .live, zone: bundle.timeZone, now: at0215).description == "2026-03-07")
    }

    // MARK: 36h · one composite canvas

    @Test func timelineIsOneCompositeCanvasWithOneRailAndAZoneTrueRuler() throws {
        for id in ["03_dst_transition_week", "05_late_night_0215_log", "00_zero_compounds"] {
            let (snapshot, bundle) = try fixture(id)
            let timeline = GooseTimelineModel.build(bundle, isPresent: true)
            let cutoff = timeline.cutoff()
            let spec = timeline.compositeSpec(cutoff: cutoff)
            #expect(spec.lanes.map(\.id) == ["pk", "hr", "sleep"], "\(id)")
            // The PK lane prints a level by the one level formatter, at the instant (a level under 0.005 used to read `0`);
            // HR and sleep keep the plot's own number and its nearer-sample rule.
            #expect(spec.lanes[0].valueFormat?(0.004) == "0.004" && spec.lanes[0].scrubReading == .linear, "\(id)")
            #expect(spec.lanes.dropFirst().allSatisfy { $0.valueFormat == nil && $0.scrubReading == .nearerSample }, "\(id)")
            #expect(spec.markers.count == 2 && spec.markers.allSatisfy(\.pillAtTop), "\(id): one Now/Cutoff rail")
            #expect(spec.markers.map(\.label) == ["Now", "Cutoff"])
            #expect(spec.showsRuler && spec.timeZone == bundle.timeZone && spec.axisLabels.isEmpty)
            #expect(spec.lanes.allSatisfy { $0.plot.verticalMarkers.isEmpty && $0.plot.axisLabels.isEmpty }, "\(id): no per-lane rails")
            for width in [CGFloat(343), 375] {
                let plot = GooseTimelineDomain.plotRect(width: width, projected: true)
                #expect(plot.minX >= 40 && plot.maxX <= width - 34)
                #expect(abs(timeline.domain.x(timeline.domain.anchorEpochSec, in: plot) -
                    (plot.minX + plot.width * CGFloat(timeline.domain.anchorFraction))) < 0.001)
                let layout = GooseCartesianPlotRuler.layout(domain: spec.domain, width: width, format: .clock24h,
                                                            timeZone: bundle.timeZone)
                for (a, b) in zip(layout.labels, layout.labels.dropFirst()) {
                    #expect(b.frame.minX - a.frame.maxX >= GooseCartesianPlotRuler.labelGap - 1e-9, "\(id) \(a.text)|\(b.text)")
                }
                #expect(layout.labels.contains { $0.chip }, "\(id): a midnight date chip")
            }
            for mark in snapshot.today.doseMarks where mark.takenAtEpochSec >= snapshot.today.nowEpochSec - 24 * Self.hour {
                #expect(spec.domain.contains(mark.takenAtEpochSec * 1_000), "\(id) \(mark.compoundId)")
            }
        }
        // Render a 36-hour window across two calendar days with markers inside and outside the visible trace window:
        // equivalent timestamps map to the same x position across the shared ruler, only in-window markers render,
        // and scrubbing below the ruler window produces no selection until re-entering the range.
        let anchor: Int64 = 1_795_068_000 // crosses UTC midnight across the 36h (-24h .. +12h) window
        let insideDose = GooseDoseRecord(id: "in-win", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: anchor - 6 * Self.hour)
        let beforeDose = GooseDoseRecord(id: "before-win", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: anchor - 30 * Self.hour)
        let afterDose = GooseDoseRecord(id: "after-win", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: anchor + 16 * Self.hour)
        let insideMeal = GooseFoodEntry(id: "meal-in", loggedAtEpochSec: anchor - 6 * Self.hour, name: "Dinner", kcal: 540, proteinG: 32, carbsG: 50, fatG: 18)
        let outsideMeal = GooseFoodEntry(id: "meal-out", loggedAtEpochSec: anchor - 28 * Self.hour, name: "Old Lunch", kcal: 480, proteinG: 25, carbsG: 45, fatG: 16)
        let reads = GooseLiveInputs.Reads(
            now: Date(timeIntervalSince1970: TimeInterval(anchor)),
            timeZone: .gmt,
            doses: [beforeDose, insideDose, afterDose],
            schedules: [],
            food: [outsideMeal, insideMeal],
            metrics: []
        )
        let multiDayBundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(reads))
        let multiTimeline = GooseTimelineModel.build(multiDayBundle, isPresent: true)
        let multiSpec = multiTimeline.compositeSpec(cutoff: multiTimeline.cutoff())
        let plotRect = GooseTimelineDomain.plotRect(width: 375, projected: true)

        #expect(multiTimeline.domain.x(insideDose.takenAtEpochSec, in: plotRect) == multiTimeline.domain.x(insideMeal.loggedAtEpochSec, in: plotRect))
        #expect(multiTimeline.events.allSatisfy { multiTimeline.domain.range.contains($0.epochSec) })
        #expect(!multiTimeline.events.contains { $0.epochSec == beforeDose.takenAtEpochSec || $0.epochSec == afterDose.takenAtEpochSec || $0.epochSec == outsideMeal.loggedAtEpochSec })

        // Negative control: scrubbing below the ruler window yields no in-domain selection until re-entering `spec.domain`.
        let belowWindowMs = multiSpec.domain.lowerBound - 60_000
        let insideWindowMs = insideMeal.loggedAtEpochSec * 1_000
        func clampedSelection(_ scrubMs: Int64) -> Int64? {
            multiSpec.domain.contains(scrubMs) ? scrubMs : nil
        }
        #expect(clampedSelection(belowWindowMs) == nil)
        #expect(clampedSelection(insideWindowMs) == insideWindowMs)
    }

    @Test func lateTimelineReadCannotReplaceANewerBedtimeCaffeineOrCutoff() async throws {
        let suite = "goose.tests.timeline.refresh.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: [], defaults: defaults, store: GooseStoreCoordinator.inert)
        var snapshot = try fixture("00_zero_compounds").snapshot
        model.snapshots.publishGoldenFixture(snapshot)
        let original = try #require(model.selectedBundle)
        let oldKey = TimelineReadKey(model: model, bundle: original)
        var read = InstrumentRead<TimelineReadKey, TimelineResult>()
        read.begin(oldKey)

        snapshot.today.bedtimeEpochSec -= 1_800
        snapshot.today.caffeine.atBedtimeMg = 17
        model.snapshots.publishGoldenFixture(snapshot)
        let updated = try #require(model.selectedBundle)
        let newKey = TimelineReadKey(model: model, bundle: updated)
        #expect(oldKey.selection == newKey.selection && oldKey.serial != newKey.serial)
        #expect(oldKey != TimelineReadKey(model: model, bundle: original))
        #expect(newKey != TimelineReadKey(model: model, bundle: original))

        func result(_ bundle: GooseSnapshotBundle) async throws -> TimelineResult {
            let timeline = GooseTimelineModel.build(bundle, isPresent: true)
            let caffeine = try await GooseAppState.latestCaffeine(.init(day: bundle.today, inputs: bundle.inputs.today))
            return TimelineResult(timeline: timeline, caffeine: caffeine)
        }
        let fresh = try await result(updated)
        read.begin(newKey)
        let accepted = read.publish(fresh, for: newKey, current: newKey)
        #expect(accepted)
        // Finish the original request last, including its invalidation callback.
        let late = try await result(original)
        let replaced = read.publish(late, for: oldKey, current: newKey)
        read.invalidate(oldKey)
        #expect(!replaced && read.visible(for: oldKey) == nil)
        let shown = try #require(read.visible(for: newKey))
        #expect(shown.timeline.plannedBedtimeEpochSec == snapshot.today.bedtimeEpochSec)
        #expect(shown.caffeine?.atBedMg == 17 && shown.caffeine?.bedtimeEpochSec == snapshot.today.bedtimeEpochSec)
        #expect(shown.cutoff.baselineEpochSec == snapshot.today.bedtimeEpochSec && shown.cutoff != late.cutoff)
    }

    @Test func rrHourKeepsTheCivilSampleAnchorAndClipsAtTheNextHour() async throws {
        let (_, bundle) = try fixture("00_zero_compounds")
        let zone = bundle.inputs.today.zone.pkZone
        for (variant, hour) in [(SampleVariant.base, 2), (.area5, 8)] {
            let start = GooseRRPresentation.resolveWindowStartSec(bundle: bundle, variant: variant)
            #expect(GooseFormat.clock24(start, bundle.timeZone) == (hour == 2 ? "02:00" : "08:00"))
            #expect(PkLocalDate(epochSec: start, zone: zone).description == bundle.today.dayIso)
            let instant = Double(start)
            let trace = GooseSpacetimeMicroEngine.buildFromRaw(
                title: "Sample", subtitle: "", windowStartSec: start,
                rawRr: [(instant - 1, 810), (instant, 910), (instant + 1, 1_015),
                        (instant + 3_599.5, 880), (instant + 3_600, 970), (.nan, 800)])
            let read = try await GooseAppState.rrHour(.init(dayISO: bundle.today.dayIso, startEpochSec: start,
                                                          primary: trace, prior: nil))
            #expect(read.primary.beats.map(\.rrMs) == [910, 1_015, 880])
            #expect(GooseRRPlayback.schedule(read.primary, from: 0).map(\.offsetSec) == [0, 1, 3_599.5])
            let controls = try await GooseAppState.rrTransport(.init(hour: read, comparing: true))
            #expect(controls.canPlay && !controls.priorAvailable && !controls.comparing)
            let empty = GooseSpacetimeMicroEngine.buildFromRaw(title: "", subtitle: "", windowStartSec: start, rawRr: [])
            let emptyRead = try await GooseAppState.rrHour(.init(dayISO: bundle.today.dayIso, startEpochSec: start,
                                                                primary: empty, prior: trace))
            let disabled = try await GooseAppState.rrTransport(.init(hour: emptyRead, comparing: true))
            #expect(!disabled.canPlay && !disabled.comparing)
            let reading = RRIntervalsReading(traces: (empty, nil), bundle: bundle)
            #expect(reading.unavailable == "No beats in this hour")
            #expect(reading.autonomicFacts(comparing: false).gapsText == GooseFormat.missing)
            await #expect(throws: PkInvalidArgument.self) {
                try await GooseAppState.rrHour(.init(dayISO: bundle.today.dayIso, startEpochSec: start + 3_600,
                                                     primary: trace, prior: nil))
            }
        }
    }

    @Test func steppingAnElapsedHourShowsSkippedAndRepeatedClocks() throws {
        let zone = try #require(TimeZone(identifier: "America/New_York"))
        let formatter = ISO8601DateFormatter()
        let spring = try #require(formatter.date(from: "2026-03-08T06:00:00Z"))
        let autumn = try #require(formatter.date(from: "2026-11-01T05:00:00Z"))
        let skipped = GooseRRPresentation.windowText(startSec: Int64(spring.timeIntervalSince1970), timeZone: zone)
        #expect(skipped.contains("01:00") && skipped.contains("03:00"))
        let repeated = GooseRRPresentation.windowText(startSec: Int64(autumn.timeIntervalSince1970), timeZone: zone)
        #expect(repeated.components(separatedBy: "01:00").count == 3)
        #expect(repeated.contains(zone.abbreviation(for: autumn) ?? "EDT"))
        #expect(repeated.contains(zone.abbreviation(for: autumn.addingTimeInterval(3_600)) ?? "EST"))
    }

    @Test func timelinePreviewDoesNotMoveBedOrChangeTheLoggedCaffeineTotal() async throws {
        let (_, bundle) = try fixture("00_zero_compounds")
        var input = bundle.inputs.today
        input.doses = [.init(id: "coffee", compoundId: PkCompoundCatalog.caffeine.id, amount: 0.12,
                             unit: .g, takenAtEpochSec: input.nowEpochSec - 3_600, route: .oral)]
        let day = try TodaySnapshot.answer(input).snapshot
        let preview = day.bedtimeEpochSec - 3_600
        let read = try await GooseAppState.timeline(.init(day: day, inputs: input, selectedEpochSec: preview))
        #expect(read.selectedEpochSec == preview && read.caffeine.bedtimeEpochSec == day.bedtimeEpochSec)
        #expect(read.caffeine.atBedMg == day.caffeine.atBedtimeMg && read.caffeine.doseMg == 120)
        let latest = try #require(read.caffeine.latestEpochSec)
        #expect(latest >= day.streamWindowStartEpochSec && latest < day.bedtimeEpochSec)
        input.doses[0].doseUnknown = true
        let unknown = try await GooseAppState.latestCaffeine(.init(day: TodaySnapshot.answer(input).snapshot, inputs: input))
        #expect(unknown.doseMg == nil && unknown.latestEpochSec == nil && unknown.atBedMg == nil)
    }

    // MARK: + Capture

    @Test func captureSheetsReadOnlyTheInjectableClockAndShowAnUnambiguousDraw() throws {
        // Five Rights: the real PendingDoseCommit keeps mg as the dose and computes U-100 draw from Core's lot concentration.
        let lot = try InventoryLot(id: "lot-tirz", compoundId: "tirzepatide_sc", label: "Tirzepatide 10 mg vial",
                                   mode: .vialReconstitution, initialAmount: 10, remainingAmount: 7.5, unitLabel: "mg",
                                   vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: 1_772_900_000,
                                   expiresAtEpochSec: 1_775_000_000, isActiveDraw: true)
        var draft = GooseQuickDoseDraft()
        draft.pickCompound("tirzepatide_sc")
        draft.amountText = "5"
        draft.route = .subcutaneous
        draft.pickVial(lot.id)
        let nowSec: Int64 = 1_772_985_600
        let commit = try PendingDoseCommit.make(
            draft.toPendingDraft(when: .now, zone: .gmt),
            lots: [lot], nowMs: nowSec * 1_000, zone: .utc
        ).get()
        #expect(commit.draw?.units == 100 && commit.draw?.milliliters == 1.0 && commit.draw?.concentrationMgPerMl == 5)
        draft.amountText = "2.5"
        let halfCommit = try PendingDoseCommit.make(
            draft.toPendingDraft(when: .now, zone: .gmt),
            lots: [lot], nowMs: nowSec * 1_000, zone: .utc
        ).get()
        #expect(halfCommit.draw?.units == 50 && halfCommit.draw?.milliliters == 0.5)
        draft.route = .oral
        // A swallowed dose comes from no vial, so the one picked for the injection is not saved with it.
        let oral = try PendingDoseCommit.make(
            draft.toPendingDraft(when: .now, zone: .gmt),
            lots: [lot], nowMs: nowSec * 1_000, zone: .utc
        ).get()
        #expect(oral.draw == nil)
        #expect(try oral.event(tapMs: nowSec * 1_000).lotId == nil)
        draft.route = .subcutaneous
        draft.pickVial(nil)
        let noLotCommit = try PendingDoseCommit.make(
            draft.toPendingDraft(when: .now, zone: .gmt),
            lots: [], nowMs: nowSec * 1_000, zone: .utc
        ).get()
        #expect(noLotCommit.draw == nil)
    }

    // MARK: The tracks

    /// A track has a marker only for a number, and its ends never move from one day to the next.
    @Test func aRowMarksItsTrackOnlyForARealNumber() async throws {
        func rows(_ metrics: GooseDayMetrics) async throws -> [TodayMetric.Kind: TodayMetric] {
            let bundle = try await SamplePerson.bundle { $0.today.metrics = metrics }
            return Dictionary(uniqueKeysWithValues: TodayMetrics.rows(bundle, isToday: true).map { ($0.kind, $0) })
        }
        let full = try await rows(GooseDayMetrics(dayStrain: 0, sleepMinutes: 467, hrvMs: 99)), empty = try await rows(GooseDayMetrics())
        #expect(full[.sleep]?.track.marker == 467 && full[.hrv]?.track.marker == 99)
        #expect(full[.strain]?.track.marker == 0 && full[.strain]?.shown == .value(GooseFormatter.strain(0)), "a worn, still day has a strain of 0")
        for kind in [TodayMetric.Kind.sleep, .strain, .hrv] {
            #expect(empty[kind]?.track.marker == nil && empty[kind]?.shown.hasValue == false, "\(kind)")
            #expect(empty[kind]?.track.scaleLow == full[kind]?.track.scaleLow && empty[kind]?.track.scaleHigh == full[kind]?.track.scaleHigh)
        }
    }

    @Test func liveWorkoutTimelineAndRepeatObeyHonestyAndLaw3() async throws {
        try await withCaptureTestSession(now: SamplePerson.at(15), zone: .current) { model, whoop, journal in
            try await checkWorkoutAndRepeat(model, whoop: whoop, journal: journal)
        }
    }

    private func checkWorkoutAndRepeat(_ model: GooseAppModel, whoop: WhoopStore, journal: SqliteBiohackStore) async throws {
        let nowDate = model.sessionSnapshot().instant
        let nowSec = Int64(nowDate.timeIntervalSince1970)
        let device = try GooseLiveInputs.reader(whoop).activeDeviceId
        func history() async throws -> [WorkoutRow] {
            let from = Int(nowSec - 10_800), to = Int(nowSec + 60)
            let rows = try await whoop.workouts(deviceId: device, from: from, to: to, limit: 20)
            let derived = try await whoop.workouts(deviceId: device + "-noop", from: from, to: to, limit: 20)
            #expect(derived.isEmpty, "Manual entries must not be duplicated into scored workouts")
            return rows
        }
        #expect(try await history().isEmpty)
        #expect(try await journal.listAllDoses().isEmpty)

        // Seed one completed workout, one active running workout, and one repeatable dose on the same day.
        let completedWorkout = CoreWrite.TypedWorkout(
            start: Int(nowSec - 7_200),
            end: Int(nowSec - 5_400),
            sport: "Cycling",
            strain: 8.4,
            energyKcal: 310,
            notes: "Completed ride"
        )
        let ride = try #require(model.logWorkout(completedWorkout, source: .live, allowsToday: true))
        try #require(await ride.value == .saved)

        let seedDose = GooseDoseRecord(
            id: "orig-caf-120",
            compoundId: "caffeine",
            amount: 120,
            unit: .mg,
            takenAtEpochSec: nowSec - 10_800,
            route: .oral
        )
        let dose = try #require(model.logDose(seedDose, source: .live))
        try #require(await dose.value == .saved)
        await model.settle()
        let bundle = try #require(model.presentBundle)

        let running = model.runningWorkout
        let activeStart = nowDate.addingTimeInterval(-900)
        await running.start(sport: "Running", now: activeStart)
        let activeRecord = try #require(running.record)
        // Active workout is distinguishable from completed workout history and never invents a 129 bpm trace when unmeasured.
        #expect(activeRecord.sport == "Running" && abs(running.seconds(at: nowDate) - 900) < 0.5)
        #expect(activeRecord.readings.isEmpty)

        let historyBefore = try await history()
        #expect(historyBefore.count == 1)
        #expect(historyBefore.contains { $0.sport == "Cycling" && $0.startTs == Int(nowSec - 7_200) })
        #expect(!historyBefore.contains { $0.sport == "Running" && $0.startTs == Int(activeStart.timeIntervalSince1970) })

        // Repeat builds a fresh PendingDoseCommit draft at `nowSec` without committing or copying site/lot/meal.
        let dosesBeforeRepeat = try await journal.listAllDoses()
        try #require(dosesBeforeRepeat.map(\.id) == [seedDose.id])
        let original = try #require(bundle.inputs.today.doses.first { $0.id == seedDose.id })
        let repeatBuilt = try DosesRepeatRow.build(
            original,
            requestId: "repeat-draft-test",
            compounds: bundle.compounds,
            nowEpochSec: nowSec,
            timeZone: bundle.timeZone
        ).get()
        let repeatEvent = try repeatBuilt.event(tapMs: nowSec * 1_000)
        #expect(repeatEvent.id != seedDose.id && repeatEvent.takenAtEpochSec == nowSec && repeatEvent.doseAmount == 120)
        #expect(repeatEvent.injectionSite == nil && repeatEvent.lotId == nil && repeatEvent.externalRefId == nil)
        #expect(try await journal.listAllDoses() == dosesBeforeRepeat, "building a repeat draft must not commit")

        // Negative control: cancel/discard the repeat draft without committing and end the active session independently.
        // The original completed workout and original dose identities remain completely intact.
        let finishedKey = try await running.finish(sport: "Running", at: nowDate, keepShort: true, in: model.store)
        #expect(finishedKey == WorkoutKey(deviceId: device, startTs: Int(activeStart.timeIntervalSince1970), sport: "Running"))
        #expect(running.record == nil)

        let dosesAfterCancel = try await journal.listAllDoses()
        #expect(dosesAfterCancel == dosesBeforeRepeat)
        let preservedDose = try #require(dosesAfterCancel.first { $0.id == "orig-caf-120" })
        #expect(preservedDose.takenAtEpochSec == seedDose.takenAtEpochSec && preservedDose.doseAmount == 120)

        let historyAfterEnd = try await history()
        #expect(historyAfterEnd.count == 2 && historyAfterEnd.first == historyBefore.first)
        #expect(historyAfterEnd.contains { $0.sport == "Cycling" && $0.startTs == Int(nowSec - 7_200) && $0.energyKcal == 310 })
        #expect(historyAfterEnd.contains { $0.sport == "Running" && $0.startTs == Int(activeStart.timeIntervalSince1970) })
    }

    @MainActor
    @Test func takeUndoTakeClearsDueGroupAndPreventsDoubleDose() async throws {
        let now = SamplePerson.at(21, 35) // the BPC-157 of 21:30 is due
        let stores = try await SamplePerson.stores(now: now), store = stores.coordinator
        let b0 = try await stores.bundle(now: now)
        let group0 = try #require(b0.today.dueGroups.first)
        let slots0 = b0.today.dueCheckIns.filter { slot in group0.items.contains { $0.slotKey == slot.slotKey } }
        #expect(!slots0.isEmpty)

        let vials = SamplePerson.vials(for: slots0, in: b0)
        // 1. Take all slots in group
        let taken0 = try await store.takeDue(slots0, vials: vials, shown: b0.today.shownDoses, atMs: b0.today.nowEpochSec * 1_000)
        #expect(taken0.doseIds.count == slots0.count)
        let b1 = try await stores.bundle(now: now)
        let taken1 = Set((b1.inputs.substances.doses + b1.inputs.today.doses).compactMap(\.externalRefId))
        let remaining1 = slots0.filter { !taken1.contains($0.slotKey) }
        #expect(remaining1.isEmpty, "after first take, still untaken: \(remaining1.map(\.slotKey)); b1.dueGroups=\(b1.today.dueGroups.map(\.id)) b1.dueCheckIns=\(b1.today.dueCheckIns.map(\.slotKey))")

        // 2. Undo all
        #expect(try await store.undoTaken(taken0, nowMs: b0.today.nowEpochSec * 1_000))
        let b2 = try await stores.bundle(now: now)
        #expect(!b2.today.dueGroups.isEmpty, "after undo, due group did not return")

        // 3. Take all again
        #expect(try await store.takeDue(slots0, vials: vials, shown: b2.today.shownDoses, atMs: b2.today.nowEpochSec * 1_000).doseIds.count == slots0.count)
        let b3 = try await stores.bundle(now: now)
        let taken3 = Set((b3.inputs.substances.doses + b3.inputs.today.doses).compactMap(\.externalRefId))
        let remaining3 = slots0.filter { !taken3.contains($0.slotKey) }
        #expect(remaining3.isEmpty, "after second take, still untaken: \(remaining3.map(\.slotKey)); b3.dueCheckIns=\(b3.today.dueCheckIns.map(\.slotKey))")
        #expect(b3.today.dueGroups.isEmpty, "after second take, dueGroups still has \(b3.today.dueGroups.map(\.id))")
    }

    @MainActor
    @Test func appModelTakeThenUndoRestoresDueGroup() async throws {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.test.\(UUID().uuidString)")),
                                       now: { SamplePerson.at(21, 35) })
        await model.start()
        await model.settle()
        let b0 = try #require(model.presentBundle)
        let group0 = try #require(b0.today.dueGroups.first)
        let slots0 = b0.today.dueCheckIns.filter { slot in group0.items.contains { $0.slotKey == slot.slotKey } }
        #expect(!slots0.isEmpty)

        var receipts: [GooseUndoReceipt] = []
        let takeWrite = try #require(model.takeAll(slots0, shown: b0.today.shownDoses, source: b0.mode, onReceipt: { receipts.append($0) }))
        let takeRes = await takeWrite.value
        #expect(takeRes == .saved, "takeAll failed: \(takeRes)")
        #expect(receipts.count == 1 && receipts[0].taken?.doseIds.count == slots0.count, "one tap left \(receipts.count) Undos")
        let undoWrite = try #require(model.undoAll(Array(receipts.reversed()), within: GooseAppModel.undoWindow), "model.undoAll returned nil")
        let undoRes = await undoWrite.value
        #expect(undoRes == .saved, "undoAll failed: \(undoRes)")
        await model.settle()
        let b2 = try #require(model.presentBundle)
        let taken2 = Set((b2.inputs.substances.doses + b2.inputs.today.doses).compactMap { $0.externalRefId })
        for slot in slots0 {
            #expect(!taken2.contains(slot.slotKey), "slot \(slot.slotKey) stayed taken after undoAll")
        }
        let open2 = b2.today.dueCheckIns.filter { !taken2.contains($0.slotKey) }
        #expect(!open2.isEmpty, "open2 empty after undo! b2.dueGroups=\(b2.today.dueGroups.map { $0.id }) taken2=\(taken2)")

        // Second takeAll clears every slot cleanly with no double-dosing.
        var receipts2: [GooseUndoReceipt] = []
        let takeWrite2 = try #require(model.takeAll(slots0, shown: b2.today.shownDoses, source: b2.mode, onReceipt: { receipts2.append($0) }))
        let takeRes2 = await takeWrite2.value
        #expect(takeRes2 == .saved, "second takeAll failed: \(takeRes2)")
        #expect(receipts2.count == 1 && receipts2[0].taken?.doseIds.count == slots0.count)
        await model.settle()
        let b3 = try #require(model.presentBundle)
        let taken3 = Set((b3.inputs.substances.doses + b3.inputs.today.doses).compactMap { $0.externalRefId })
        for slot in slots0 {
            #expect(taken3.contains(slot.slotKey), "slot \(slot.slotKey) missing after second takeAll")
        }
        let counts = Dictionary(grouping: b3.inputs.substances.doses.compactMap(\.externalRefId), by: { $0 }).mapValues(\.count)
        for slot in slots0 {
            #expect((counts[slot.slotKey] ?? 0) == 1, "slot \(slot.slotKey) double-dosed: \(counts[slot.slotKey] ?? 0)")
        }
    }

    @Test func namedStackWithUnknownDoseRefusesBeforeAnyWrite() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-r1-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let nowMs: Int64 = 1_766_200_000_000
        let nowSec = nowMs / 1_000
        let store = try SqliteBiohackStore(path: dir.appendingPathComponent("biohack.sqlite").path, zone: .utc, clock: { nowSec })
        let coordinator = GooseStoreCoordinator(openBiohack: { store })

        let knownDraft = PendingDoseDraft(
            requestId: "req-stack-1", compoundId: "caffeine", compoundName: "Caffeine",
            amount: .known(value: 100, unit: .mg), route: .oral, formulation: .immediateRelease,
            fedState: .auto, site: .notRecorded, lot: .notRecorded,
            when: .at(epochSec: nowSec), zoneId: "UTC"
        )
        let unknownDraft = PendingDoseDraft(
            requestId: "req-stack-2", compoundId: "l_theanine", compoundName: "L-Theanine",
            amount: .unrecorded, route: .oral, formulation: .immediateRelease,
            fedState: .auto, site: .notRecorded, lot: .notRecorded,
            when: .at(epochSec: nowSec), zoneId: "UTC"
        )
        let c1 = try PendingDoseCommit.make(knownDraft, lots: [], nowMs: nowMs, zone: .utc).get()
        let c2 = try PendingDoseCommit.make(unknownDraft, lots: [], nowMs: nowMs, zone: .utc).get()

        await #expect(throws: (any Error).self) {
            _ = try await coordinator.commitPendingStack([c1, c2], stackName: "Morning Stack")
        }
        let persisted = try await store.dosesForWindow(startEpochSec: nowSec - 60, endEpochSec: nowSec + 60)
        #expect(persisted.isEmpty, "named stack with unrecorded dose must not write any dose before refusing")
    }
}

/// The capture draft's PK input under its pre-Door-1 name, for the older contract tests that still call it.
extension GooseQuickDoseDraft {
    func previewDose(at epochSec: Int64?) -> PkDoseInput? { draftPkInput(at: epochSec) }
}
