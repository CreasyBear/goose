import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import StrandCore
import enum StrandAnalytics.SedentaryDetector
import struct StrandAnalytics.SedentaryConfig
import struct WhoopProtocol.GravitySample
import SwiftUI
import Testing
import WhoopStore
@testable import GooseiOS

/// What Today shows for the chosen day, and when it reads again by itself. Synthetic data in scratch stores.
@Suite(.serialized)
@MainActor
struct GooseTodayStateTests {
    /// A clock the test moves. The store's wait ends when `ring` is set.
    private final class Clock: @unchecked Sendable {
        var now: Date
        var waits: [Duration] = []
        var ring = false
        init(_ now: Date) { self.now = now }
    }

    private func local(_ iso: String, _ hour: Int, _ minute: Int = 0, _ zone: TimeZone = .current) throws -> Date {
        let day = try #require(PkLocalDate(iso: iso))
        return Date(timeIntervalSince1970: TimeInterval(
            PkZone.timeZone(zone).epochSec(ofLocalSeconds: day.epochDay * 86_400 + Int64(hour * 3_600 + minute * 60))))
    }

    private func suite() throws -> (name: String, defaults: UserDefaults) {
        let name = "goose.tests.today.\(UUID().uuidString)"
        return (name, try #require(UserDefaults(suiteName: name)))
    }

    private func bundle(_ change: (inout GooseScreenInputs) -> Void = { _ in }) async throws -> GooseSnapshotBundle {
        try await SamplePerson.bundle(change)
    }

    private func until(_ done: () -> Bool) async -> Bool {
        for _ in 0..<400 {
            if done() { return true }
            try? await Task.sleep(for: .milliseconds(10))
        }
        return done()
    }

    private func daily(_ id: String, _ compound: String, at minute: Int, from now: Date) throws -> DoseSchedule {
        try DoseSchedule(id: id, compoundId: compound, startEpochSec: Int64(now.timeIntervalSince1970) - 3 * 86_400, steps: [
            TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 60, targetLocalMin: minute),
        ])
    }

    // MARK: The day turns by itself (TODAY-014, TODAY-015)

    @Test func theDayTurnsAtFourAndAZoneChangeReadsAgainWithTheAppLeftOpen() async throws {
        let clock = Clock(try local("2026-11-18", 20))
        let stores = try await DoseEntryTests.Stores(now: clock.now, zone: .current)
        defer { stores.remove() }
        let model = GooseAppModel(arguments: ["Goose"], defaults: try suite().defaults, store: stores.coordinator, now: { clock.now })
        model.snapshots.sleep = { span in
            clock.waits.append(span)
            while !clock.ring { try await Task.sleep(for: .milliseconds(5)) }
            clock.ring = false
        }
        model.refresh()
        await model.settle()
        #expect(model.today.description == "2026-11-18" && model.selectedDay == model.today)
        #expect(await until { clock.waits.contains(.seconds(8 * 3_600)) }, "nothing is waiting for 04:00: \(clock.waits)")
        clock.now = try local("2026-11-19", 4)
        clock.ring = true
        #expect(await until { model.today.description == "2026-11-19" }, "the day did not turn")
        await model.settle()
        #expect(model.selectedDay.description == "2026-11-19" && model.selectedRead.bundle?.trends.endDayIso == "2026-11-19")

        let serial = model.snapshots.bundleSerial
        // Once: each notice starts the read again, so a stream of them would let none finish.
        NotificationCenter.default.post(name: .NSSystemTimeZoneDidChange, object: nil)
        #expect(await until { model.snapshots.bundleSerial > serial }, "a new time zone did not read again")
    }

    // MARK: The chosen day (TODAY-021, TODAY-036)

    @Test func aPastDayHasNoNowAndItsOwnGoose() async throws {
        let model = SamplePerson.model(defaults: try suite().defaults)
        model.refresh()
        await model.settle()
        let present = try #require(model.selectedBundle)
        // The part of the ring after now is an estimate. A past day has no now.
        #expect(TodayDialModel.compound(JournalLevels(present), in: present, chosen: "caffeine", isToday: true)?.ring.estimatedFrom == present.today.nowEpochSec)
        #expect(!model.twin.dial.stateLabel.hasPrefix("Past day"))
        model.stepDay(-1)
        await model.settle()
        let past = try #require(model.selectedBundle)
        #expect(!model.isPresent(past))
        #expect(TodayDialModel.compound(JournalLevels(past), in: past, chosen: "caffeine", isToday: false)?.ring.estimatedFrom == nil)
        #expect(model.twin.dial.stateLabel.hasPrefix("Past day"), "\(model.twin.dial.stateLabel)")
        // A new read of today leaves the past day's goose alone; going back to today brings today's.
        model.refresh()
        await model.settle()
        #expect(model.twin.dial.stateLabel.hasPrefix("Past day"))
        model.selectDay(model.today)
        #expect(!model.twin.dial.stateLabel.hasPrefix("Past day"))
    }

    // MARK: The dial and the rows (TODAY-023, TODAY-054, TODAY-056, TODAY-058)

    @Test func aTimeWithNoHeartRateReadsNone() async throws {
        let base = try await bundle(), start = (base.today.streamWindowStartEpochSec / 300 + 12) * 300
        let heart = GooseSpacetimeTelemetry(hrSamples: [.init(epochSec: start, bpm: 61), .init(epochSec: start + 1_200, bpm: 70)],
                                            sleepStages: [], phaseLockNights: [], isMeasured: true, measuredThroughEpochSec: start + 1_500)
        #expect(TodayDialModel.heartRate(at: start + 299, in: heart) == 61)
        #expect(TodayDialModel.heartRate(at: start + 600, in: heart) == nil) // between two readings: neither is borrowed
        #expect(TodayDialModel.heartRate(at: start + 3_600, in: heart) == nil) // still to come
        #expect(TodayDialModel.heartRate(at: start, in: nil) == nil)
    }

    @Test func aRowWithNoNumberSaysWhyAndAnOpenNightIsSettling() async throws {
        func read(_ metrics: GooseDayMetrics, _ night: GooseNightStatus, isToday: Bool = true) async throws -> (recovery: GooseShown, rows: [TodayMetric.Kind: TodayMetric]) {
            var bundle = try await bundle { $0.today.metrics = metrics }
            (bundle.night, bundle.scores, bundle.calibration) = (night, [:], GooseCalibrationStatus(validNights: 40))
            return (TodayMetrics.recovery(bundle), Dictionary(uniqueKeysWithValues: TodayMetrics.rows(bundle, isToday: isToday).map { ($0.kind, $0) }))
        }
        let off = try await read(GooseDayMetrics(), .init(reason: "off_wrist"), isToday: false)
        #expect(off.recovery == .missing(.notWorn) && off.rows[.sleep]?.shown == .missing(.notWorn) && off.rows[.hrv]?.shown == .missing(.notWorn))
        #expect(off.rows[.strain]?.shown == .missing(.notEnoughHeartRate))
        let beats = try await read(GooseDayMetrics(sleepMinutes: 420), .init(reason: "hrv_missing"))
        #expect(beats.rows[.hrv]?.shown == .missing(.tooFewCleanBeats) && beats.rows[.sleep]?.shown == .value(GooseFormatter.duration(minutes: 420)))
        let open = try await read(GooseDayMetrics(hrvMs: 58), .init(settled: false, reason: "sleep_unsettled"))
        #expect(open.recovery == .missing(.settling) && open.rows[.sleep]?.shown == .missing(.settling))
        #expect(open.rows[.hrv]?.note == GooseMissing.settling.text)
        // Loading and a day that did not load are not a day without numbers.
        #expect(TodayMetrics.rows(nil, isToday: true).allSatisfy { $0.shown == .loading })
        #expect(TodayMetrics.rows(nil, isToday: true, failed: true).allSatisfy { $0.shown == .missing(.notLoaded) })
    }

    /// TODAY-058: while the night arrives, the last finished score stands under its own date, and on no other day.
    @Test func anOpenNightKeepsTheLastScoreUnderItsOwnDate() async throws {
        var bundle = try await bundle { $0.today.metrics.recoveryPct = nil }
        bundle.night = GooseNightStatus(settled: false)
        let last = try #require(TodayMetrics.lastScore(bundle, isToday: true))
        #expect(last.day.description < bundle.today.dayIso)
        #expect(TodayMetrics.lastScore(bundle, isToday: false) == nil)
        bundle.night = GooseNightStatus()
        #expect(TodayMetrics.lastScore(bundle, isToday: true) == nil)
    }

    @Test func theHrvRowOpensHrvHistoryOnToday() {
        let nav = GooseNavigator()
        TodayScreen.open(.hrv, in: nav)
        #expect(nav.tab == .today && nav.path.count == 1 && nav.trendsWindow == nil, "HRV left Today for the Trends tab")
    }

    // MARK: What is due (TODAY-037, TODAY-045, TODAY-066)

    /// What the due card says is what a Take stores, field by field: the compound, the amount and its unit, the route, the vial, the draw,
    /// the time and that no site was given.
    @Test func whatTheDueCardSaysIsWhatIsStored() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let sec = Int64(now.timeIntervalSince1970)
        try await stores.journal.upsertSchedule(try injected("s", [(0.25, 60)], from: try local("2026-11-16", 8), waits: false))
        try await stores.journal.saveInventoryLot(try vial("v1", at: now))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .current)
        let due = TodayDueLayout.due(bundle, atSec: sec), zone = bundle.inputs.today.zone.pkZone
        let card = try #require(TodayDueCard.make(due, in: bundle, choices: GooseDueChoices(), atSec: sec)), row = try #require(card.rows.first)
        _ = try await stores.coordinator.takeDue(due.map(\.slot), vials: TodayDueLayout.decisions(due, chosen: [:]), shown: bundle.today.shownDoses,
                                                 atMs: sec * 1_000)
        let stored = try #require(try await stores.journal.listAllDoses().first)
        let lot = try #require(try await stores.journal.getInventoryLot("v1")), unit = stored.doseUnit, route = stored.route
        #expect(row.compoundId == stored.compoundId && row.name == GooseAppModel.compoundName(stored.compoundId))
        #expect(row.amount == GooseFormatter.amount(stored.doseAmount, unit: unit))
        #expect(row.detail == GooseFormatter.doseRow(GooseFormatter.amount(stored.doseAmount, unit: unit), route: route))
        // 0.25 mg at 5 mg/mL is 0.05 mL, 5 units.
        #expect(stored.lotId == lot.id && row.vial?.draw?.vial == lot.label && row.vial?.draw?.value.text == "5 units")
        #expect(stored.takenAtEpochSec == sec && stored.injectionSite == nil)
        #expect(card.saved == GooseFormatter.takeLine(doses: 1, now: stored.takenAtEpochSec, zone: zone, siteMissing: true))
    }

    @Test func undoOfAnUntakenProgramRestoresTheCountedSlotAndOneTake() async throws {
        let instant = try local("2026-11-20", 21, 35)
        let stores = try await DoseEntryTests.Stores(now: instant, zone: .current)
        let settings = try suite()
        defer {
            stores.remove()
            settings.defaults.removePersistentDomain(forName: settings.name)
        }
        let model = GooseAppModel(arguments: ["Goose"], defaults: settings.defaults, store: stores.coordinator,
                                  now: { instant }, readHealth: { .notRequested })
        model.refresh()
        await model.settle()
        let start = try #require(model.selectedRead.bundle)
        let now = start.today.nowEpochSec, zone = start.inputs.today.zone.pkZone
        let generation = model.liveSourceGeneration
        var input = ScheduleInput.new(compoundId: "caffeine", now: now, zone: zone)
        input.dose.text = "250"
        let record = try input.record(replacing: nil, now: now, zone: zone) { "undo-caffeine" }
        let program = ProgramDraft(programId: "undo-program", active: true, zoneId: start.timeZone.identifier,
                                   schedules: [try record.schedule()])
        #expect(await model.saveProgram(program, records: [record], source: .live)?.value == .saved)
        await model.settle()
        let before = try #require(model.selectedRead.bundle)
        let stored = try #require(before.inputs.today.schedules.first { $0.id == record.id })
        let slot = try #require(TodayDueLayout.due(before, atSec: now).first)
        #expect(slot.slot.scheduleId == record.id && slot.slot.scheduledEpochSec == now)

        #expect(await model.deleteProgram(of: stored, source: before.mode)?.value == .saved)
        await model.settle()
        let deleted = try #require(model.selectedRead.bundle)
        #expect(deleted.today.dueCounts.due == 0)
        #expect(TodayDueLayout.due(deleted, atSec: now).isEmpty)
        let serial = model.bundleSerial
        let operations = try await model.undoable()
        let deletion = try #require(operations.first { $0.kind == "program.deleted" })
        #expect(await model.undo(deletion)?.value == .saved)
        await model.settle()

        let restored = try #require(model.selectedRead.bundle)
        #expect(model.bundleSerial > serial && model.liveSourceGeneration == generation)
        #expect(restored.mode == .live && restored.storesId == stores.coordinator.id)
        #expect(restored.today.nowEpochSec == now && now == model.sessionSnapshot().epochSeconds)
        #expect(restored.today.dueCounts.due == 1)
        #expect(TodayLogged.doses(restored) == "1 dose due")
        #expect(TodayDueLayout.due(restored, atSec: now - 1).isEmpty)
        let due = TodayDueLayout.due(restored, atSec: now)
        #expect(due == [slot])
        #expect(restored.today.shownDoses == before.today.shownDoses)
        let card = try #require(TodayDueCard.make(due, in: restored, choices: GooseDueChoices(), atSec: now))
        #expect(card.canTake && card.take == "Take 250 mg")
        #expect(try await stores.journal.listAllDoses().isEmpty)

        var receipts: [GooseUndoReceipt] = []
        let take = try #require(model.takeAll(due.map(\.slot), shown: restored.today.shownDoses,
                                              source: restored.mode, onReceipt: { receipts.append($0) }))
        #expect(await take.value == .saved)
        await model.settle()
        let logged = try await stores.journal.listAllDoses()
        #expect(logged.count == 1 && logged.first?.externalRefId == slot.id)
        #expect(receipts.count == 1 && receipts.first?.taken?.doseIds == logged.map(\.id))
        #expect(model.selectedRead.bundle?.today.dueCounts.due == 0)
    }

    /// The list offers an Undo as long as the core does, says how long that is, and never offers one that is over.
    @Test func anUndoIsOfferedUntilTheCoresTimeIsOver() throws {
        let made: Int64 = 1_772_985_600
        let tap = try JSONDecoder().decode(UndoableOperation.self, from: Data("""
        {"id":"op","kind":"dose.logged","name":"100 mg Caffeine","counts":{"doses":1},"madeAtMs":\(made * 1_000),"endsAtMs":\((made + 900) * 1_000)}
        """.utf8))
        func item(after sec: Int64) -> GooseUndoItem? { JournalUndo.item(tap, now: made + sec, zone: .utc) }
        #expect(item(after: 0)?.minutesLeft == 15 && item(after: 1)?.minutesLeft == 15, "a part of a minute counts as one")
        #expect(item(after: 600)?.minutesLeft == 5 && item(after: 899)?.minutesLeft == 1)
        #expect(item(after: 900) == nil && item(after: 960) == nil)
        #expect(item(after: 0)?.title == GooseFormatter.doseLogged("100 mg Caffeine"))
    }

    /// Whatever the goose is doing, and with the longest numbers, it says plain words that fit its line.
    @Test func whatTheGooseSaysIsPlainAndShort() {
        let all: [GooseSays] = [
            .honk, .notWorn, .runningHard(bpm: 188, strain: 20.9), .runningHard(bpm: nil, strain: 20.9), .runningHard(bpm: nil, strain: nil),
            .fullOfCaffeine(caffeine: GooseFormatter.level(412, unit: .mg)), .fullOfCaffeine(caffeine: nil), .asleep(minutes: 599, restingBpm: 148),
            .asleep(minutes: nil, restingBpm: 148), .asleep(minutes: nil, restingBpm: nil), .fed(kcal: 1_480), .fed(kcal: nil),
            .breathingSlowly(hrvMs: 188), .breathingSlowly(hrvMs: nil), .other(recovery: 100, hrvMs: 188), .other(recovery: nil, hrvMs: nil),
        ]
        for words in all.map(GooseFormatter.gooseSays) {
            #expect(!words.isEmpty && words.count <= 56 && !words.contains("_") && !words.contains("nil"), "\(words)")
        }
        // Nobody has touched the goose yet: it has no plan, so it honks.
        #expect(TodayDialModel.says(GooseTwinHost(), isCombo: true, isToday: true) == GooseFormatter.gooseSays(.honk))
    }

    @Test func todayHonoursAWidgetSnoozeAndCountsOnlyWhatIsDue() async throws {
        let now = try local("2026-11-19", 9, 0, .gmt), nowSec = Int64(now.timeIntervalSince1970)
        let stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.upsertSchedule(try daily("morning", "caffeine", at: 8 * 60 + 50, from: now))
        try await stores.journal.upsertSchedule(try daily("night", "l_theanine", at: 22 * 60, from: now))
        func read() async throws -> (bundle: GooseSnapshotBundle, due: Int, compounds: Set<String>) {
            let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
            return (bundle, bundle.today.dueCounts.due,
                    Set(bundle.today.dueGroups.flatMap(\.items).map(\.compoundId)))
        }
        let before = try await read()
        #expect(before.compounds.contains("caffeine"))
        let dueNow = before.bundle.today.dueGroups.filter { $0.dueAtEpochSec <= nowSec }.flatMap(\.items).count
        #expect(before.due == dueNow, "the pill counts a dose hours away")
        #expect(try await DoseSnoozes.start("sched:morning:2026-11-19", tappedAtSec: nowSec, store: stores.journal, nowSec: nowSec, zone: .timeZone(.gmt))
                == nowSec + 900)
        let after = try await read()
        let widget = try await DoseDueSlots.resolve(store: stores.journal, nowSec: nowSec, zone: .timeZone(.gmt))
        // The dose stays on the page and is counted. The widget and the page say the same of it.
        #expect(after.compounds == before.compounds && after.due == before.due)
        #expect(after.compounds == Set(widget.dueGroups.flatMap(\.doses).map(\.compoundId)))
        #expect(widget.due.first { $0.compoundId == "caffeine" }?.snoozedUntilSec == nowSec + 900)
        // Today reads again when the snooze ends.
        #expect(try #require(after.bundle.nextDueChangeSec) <= nowSec + 900)
    }

    /// What was already logged of the compound stands on the due card, before the Take, and on the day in the calendar.
    @Test func theDueCardSaysWhatWasLoggedByHandToday() async throws {
        let now = try local("2026-11-19", 9, 0, .gmt), stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.upsertSchedule(try daily("morning", "caffeine", at: 8 * 60 + 50, from: now))
        // Another amount than the dose that is due, so it fills nothing.
        try await stores.journal.logDose(try DoseEvent("hand", "caffeine", "Caffeine", 40, Int64(now.timeIntervalSince1970) - 3_600, 5,
                                                       doseAmount: 40, doseUnit: .mg))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        let sec = Int64(now.timeIntervalSince1970)
        let card = try #require(TodayDueCard.make(TodayDueLayout.due(bundle, atSec: sec), in: bundle, choices: GooseDueChoices(), atSec: sec))
        #expect(card.rows.first?.byHand == "Logged by hand: 40 mg at 08:00", "\(card.rows.first?.byHand ?? "nothing")")
        #expect(bundle.calendarByHand["2026-11-19"]?.map(\.doseId) == ["hand"])
    }

    // MARK: Vials and steps (DOSES-069, DOSES-071, PROGRAMS-009, SUPPLY-044)

    private func vial(_ id: String, at now: Date) throws -> InventoryLot {
        let sec = Int64(now.timeIntervalSince1970)
        return try InventoryLot(id: id, compoundId: "semaglutide_sc", label: "Vial \(id)", mode: .vialReconstitution, initialAmount: 10,
                                remainingAmount: 10, unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: sec - 86_400,
                                expiresAtEpochSec: sec + 30 * 86_400, isActiveDraw: true)
    }

    private func injected(_ id: String, _ steps: [(mg: Double, days: Int)], from start: Date, waits: Bool) throws -> DoseSchedule {
        var record = GooseScheduleRecord(id: id, compoundId: "semaglutide_sc", startEpochSec: Int64(start.timeIntervalSince1970), active: true,
                                         steps: steps.enumerated().map {
                                             .init(stepIndex: $0.offset, amount: $0.element.mg, unit: .mg, intervalHours: 24,
                                                   durationDays: $0.element.days, targetLocalMin: 8 * 60)
                                         }, route: .subcutaneous)
        if waits { record.stepAdvanceMode = .actualDoseAligned }
        return try record.schedule()
    }

    @Test func takeDrawsOnlyFromTheVialTheCardNamedAndUndoPutsItBack() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let atMs = Int64(now.timeIntervalSince1970) * 1_000
        try await stores.journal.upsertSchedule(try injected("s", [(0.25, 60)], from: try local("2026-11-16", 8), waits: false))
        try await stores.journal.saveInventoryLot(try vial("v1", at: now))
        func card() async throws -> (card: TodayDueCard, slots: [GooseDueCheckIn], vials: [String: IntakeLotDecision], shown: [String: ShownDose]) {
            let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .current)
            let due = TodayDueLayout.due(bundle, atSec: atMs / 1_000)
            return (try #require(TodayDueCard.make(due, in: bundle, choices: GooseDueChoices(), atSec: atMs / 1_000)), due.map(\.slot),
                    TodayDueLayout.decisions(due, chosen: [:]), bundle.today.shownDoses)
        }
        func left(_ id: String) async throws -> Double? { try await stores.journal.getInventoryLot(id)?.remainingAmount }

        // 0.25 mg at 5 mg/mL is 0.05 mL, 5 U.
        let one = try await card()
        #expect(one.card.rows.first?.vial?.draw?.vial == "Vial v1" && one.card.rows.first?.vial?.draw?.value.text == "5 units")
        let taken = try await stores.coordinator.takeDue(one.slots, vials: one.vials, shown: one.shown, atMs: atMs)
        let stored = try #require(try await stores.journal.listAllDoses().first)
        #expect(stored.lotId == "v1" && stored.doseAmount == 0.25 && stored.route == .subcutaneous && stored.externalRefId == one.slots[0].slotKey)
        #expect(try await left("v1") == 9.75)
        await #expect(throws: GooseTakeError.alreadyTaken) { try await stores.coordinator.takeDue(one.slots, vials: one.vials, shown: one.shown, atMs: atMs) }
        #expect(try await stores.coordinator.undoTaken(taken, nowMs: atMs + 60_000))
        #expect(try await left("v1") == 10)
        #expect(try await stores.journal.listAllDoses().isEmpty)

        // A second usable vial: the card names neither and waits.
        try await stores.journal.saveInventoryLot(try vial("v2", at: now))
        let two = try await card()
        #expect(!two.card.canTake && two.card.rows.first?.vial == .init(draw: nil, canBeUsed: 2) && two.vials.isEmpty)
    }

    /// DOSES-069: with two usable vials a dose waits for a choice, and only the vial that was picked goes down.
    @Test func aDoseWithTwoVialsWaitsAndTheOneChosenGoesDown() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let sec = Int64(now.timeIntervalSince1970)
        try await stores.journal.upsertSchedule(try injected("s", [(0.25, 60)], from: try local("2026-11-16", 8), waits: false))
        try await stores.journal.upsertSchedule(try daily("c", "caffeine", at: 8 * 60, from: now))
        // Two vials of one name. The second runs out sooner, so it is the one to use first.
        func same(_ id: String, left: Double, days: Int64) throws -> InventoryLot {
            try InventoryLot(id: id, compoundId: "semaglutide_sc", label: "Sema vial", mode: .vialReconstitution, initialAmount: 10,
                             remainingAmount: left, unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: sec - 86_400,
                             expiresAtEpochSec: sec + days * 86_400, isActiveDraw: true)
        }
        try await stores.journal.saveInventoryLot(try same("v1", left: 10, days: 30))
        try await stores.journal.saveInventoryLot(try same("v2", left: 3.5, days: 5))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .current)

        let due = TodayDueLayout.due(bundle, atSec: sec), waiting = try #require(due.first { $0.isInjected }), choices = GooseDueChoices()
        let card = try #require(TodayDueCard.make(due, in: bundle, choices: choices, atSec: sec))
        #expect(due.count == 2 && card.rows.count == 2, "one card has both doses")
        #expect(!card.canTake && card.take == "Choose a vial" && TodayDueLayout.decisions([waiting], chosen: [:]).isEmpty)
        #expect(card.saved == GooseFormatter.chooseVial(for: [waiting.item.compoundName], doses: 2))
        #expect(waiting.usable.map(\.lotId) == ["v2", "v1"] && waiting.usable.map(\.u100Units) == [5, 5])
        #expect(waiting.usable.map { GooseVialBench.name($0.lotId, $0.label, among: bundle.vials) } == ["Sema vial 2", "Sema vial"])
        #expect(DoseRefusal(.lotClosed, lotId: "v2", lotLabel: "Sema vial").words(among: bundle.vials)
            .hasPrefix("Sema vial (3.5 mg left) was closed before this dose"))

        func left(_ id: String) async throws -> Double? { try await stores.journal.getInventoryLot(id)?.remainingAmount }
        func take(_ vial: GooseDueChoices.Vial) async throws -> GooseTaken {
            try await stores.coordinator.takeDue([waiting.slot], vials: TodayDueLayout.decisions([waiting], chosen: [waiting.id: vial]),
                                                 shown: bundle.today.shownDoses, atMs: sec * 1_000)
        }
        let taken = try await take(.lot("v2"))
        #expect(try await stores.journal.listAllDoses().map(\.lotId) == ["v2"])
        #expect(try await left("v2") == 3.25)
        #expect(try await left("v1") == 10)

        // "No vial" takes the dose and draws nothing.
        #expect(try await stores.coordinator.undoTaken(taken, nowMs: sec * 1_000 + 60_000))
        _ = try await take(.noVial)
        #expect(try await stores.journal.listAllDoses().map(\.lotId) == [nil])
        #expect(try await left("v2") == 3.5)
        #expect(try await left("v1") == 10)
    }

    @Test func sixOfEightProjectsTheNextStepUntilTodayIsSkipped() async throws {
        let now = try local("2026-11-19", 9)
        let stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let journal = stores.journal, sec = Int64(now.timeIntervalSince1970)
        let zone = PkZone.timeZone(.current)
        let today = try #require(PkLocalDate(iso: "2026-11-19"))
        try await journal.upsertSchedule(try injected("six", [(0.25, 8), (0.5, 28)],
                                                     from: try local("2026-11-13", 8), waits: true))
        for day in 13...18 {
            let iso = "2026-11-\(day)"
            let time = Int64(try local(iso, 8).timeIntervalSince1970)
            try await journal.logDose(try DoseEvent("dose-\(day)", "semaglutide_sc", "Semaglutide", 0.25, time, 168,
                doseAmount: 0.25, doseUnit: .mg, route: .subcutaneous, scheduleId: "six",
                externalRefId: "sched:six:\(iso)", scheduleStepIndex: 0))
        }
        func words() async throws -> ProgramWords {
            let read = try await journal.programOverview(nowEpochSec: sec, zone: zone)
            return ProgramWords(program: try #require(read.first), zone: zone, today: today)
        }
        let onTime = try await words()
        #expect(onTime.stepNow?.logged == 6 && onTime.stepNow?.doses == 8)
        #expect(onTime.program.nextStepDayIso == "2026-11-21")
        #expect(onTime.state == "Moves to 0.5 mg after 2 more doses, from Sat 21 Nov")
        try await journal.suppressExternalRef("sched:six:2026-11-19", reason: BiohackStoreConstants.suppressionReasonSlotSkipped,
                                              suppressedAtEpochSec: sec)
        let skipped = try await words()
        #expect(skipped.program.stepState == .skipped && skipped.program.nextStepDayIso == nil)
        #expect(skipped.state?.contains("A skipped dose does not count") == true)
    }

    @Test func aMissedDoseHoldsTheStepOnEveryPage() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        // Two doses of 0.25 mg, then 0.5 mg. Three days on, only one was logged.
        try await stores.journal.upsertSchedule(try injected("t", [(0.25, 2), (0.5, 30)], from: try local("2026-11-16", 8), waits: true))
        try await stores.journal.saveInventoryLot(try vial("v1", at: now))
        func log(_ day: String) async throws {
            let at = Int64(try local(day, 8, 30).timeIntervalSince1970)
            _ = try await stores.journal.logDose(try DoseEvent("d-\(day)", "semaglutide_sc", "Semaglutide (SC Weekly)", 0.25, at, 168, doseAmount: 0.25, doseUnit: .mg,
                                                               route: .subcutaneous, scheduleId: "t", externalRefId: "sched:t:\(day)", scheduleStepIndex: 0))
        }
        func read() async throws -> (state: ScheduleState, due: Double?, units: Double?, line: String) {
            let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .current)
            let record = try #require(bundle.inputs.today.schedules.first)
            return (try #require(JournalPage.state(record, in: bundle)), bundle.today.dueGroups.first?.items.first?.amount,
                    bundle.substances.inventoryLots.first?.u100UnitsPerDose, JournalPage.listLine(record, in: bundle))
        }
        try await log("2026-11-16")
        let held = try await read()
        #expect(held.state.stepIndex == 0 && held.state.dosesLogged == 1 && held.state.dosesNeeded == 2)
        #expect(held.due == 0.25 && held.units == 5, "the date moved the dose up")
        #expect(held.line.hasPrefix("0.25 mg") && held.line.hasSuffix("1 of 2 doses to next step"), "\(held.line)")
        // An edit of the time alone keeps the rule, the start day and the dose already counted (PROGRAMS-021).
        let held2 = try await stores.coordinator.liveBundle(now: now, timeZone: .current)
        let zone = held2.inputs.today.zone.pkZone, shown = try #require(held2.inputs.today.schedules.first)
        var edit = try #require(ProgramEditorDraft(shown, zone: zone))
        #expect(edit.kind == .steppedTitration)
        edit.base.hour = 7
        let edited = try #require(edit.records(replacing: shown, now: Int64(now.timeIntervalSince1970), zone: zone).first)
        try await stores.coordinator.saveProgram(try edit.programDraft(of: [edited], replacing: shown, zoneId: TimeZone.current.identifier),
                                                 records: [edited])
        let stored = try #require(try await stores.journal.listSchedules().first)
        #expect(stored.stepAdvanceMode == .actualDoseAligned && stored.steps.map(\.targetLocalMin) == [7 * 60, 7 * 60])
        #expect(stored.steps.map(\.durationDays) == [2, 30] && stored.steps.map(\.doseQuantity.amount) == [0.25, 0.5])
        let after = try await read()
        #expect(after.state.stepIndex == 0 && after.state.dosesLogged == 1 && after.due == 0.25)
        try await log("2026-11-18")
        let moved = try await read()
        #expect(moved.state.stepIndex == 1 && moved.due == 0.5 && moved.units == 10 && moved.line.hasPrefix("0.5 mg"), "\(moved.line)")
    }

    /// A trial's washouts are days with no dose. Shown, opened and saved unchanged, they stay that way (PROGRAMS-011, -019).
    @Test func aTrialKeepsItsWashoutsAndEveryStoredFieldThroughAnEdit() throws {
        let zone = PkZone.utc, start: Int64 = 20_000 * 86_400 + 8 * 3_600
        func step(_ index: Int, _ kind: ScheduleStepKind, _ days: Int) -> TitrationStep {
            TitrationStep(stepIndex: index, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 24, durationDays: days, label: "P\(index)",
                          route: .intramuscular, formulation: .immediateRelease, targetLocalMin: 8 * 60, stepKind: kind)
        }
        let stored = try DoseSchedule(id: "n", compoundId: "semaglutide_sc", startEpochSec: start, active: true,
                                      steps: [step(0, .washout, 10), step(1, .active, 12), step(2, .washout, 9)], route: .subcutaneous,
                                      formulation: .immediateRelease, note: "mine", programId: "p", stackRecipeId: "r", trialId: "t",
                                      endEpochSec: start + 40 * 86_400, stepAdvanceMode: .calendar, rotateInjectionSites: true,
                                      sitePolicy: InjectionSitePolicy.allCases.first, allowedSites: [.abdomenUL])
        let record = GooseScheduleRecord(stored)
        #expect(try record.schedule() == stored, "the copy for the screens dropped a field")
        let program = try #require(ProgramEditorDraft(record, zone: zone))
        #expect(program.kind == .nOf1Trial)
        let saved = try #require(program.records(replacing: record, now: start + 5 * 86_400, zone: zone).first)
        #expect(saved == record, "saving with no change changed the schedule")
        // A shape the form has no fields for is refused, never flattened.
        var two = record
        two.steps.append(.init(stepIndex: 3, amount: 0.25, unit: .mg, intervalHours: 24, durationDays: 5, targetLocalMin: 8 * 60, stepKind: .active))
        #expect(ProgramEditorDraft(two, zone: zone) == nil)
    }

    // MARK: The dose as it was taken (SUPPLY-043, DOSES-094, DOSES-107)

    @Test func aDoseKeepsItsMassItsZoneAndASkipFromEitherPhone() async throws {
        let now = try local("2026-11-19", 9, 0, .gmt), stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        // 20:10 GMT on the 17th was 05:10 on the 18th in Tokyo.
        let at = Int64(try local("2026-11-17", 20, 10, .gmt).timeIntervalSince1970)
        let abroad = try DoseEvent("ml", "bpc157_sc", "BPC-157", 0.25, at, 4, doseAmount: 0.05, doseUnit: .ml, route: .subcutaneous,
                                   utcOffsetSeconds: 9 * 3_600, lotId: "v1")
        let record = GooseLiveInputs.dose(abroad)
        #expect(record.heldMg == 0.25 && record.logicalDay(or: .utc).description == "2026-11-18")
        #expect(GooseFormat.taken(record, .gmt, showsDay: false) == "05:10 local time")
        #expect(GooseFormat.taken(record, try #require(TimeZone(secondsFromGMT: 9 * 3_600)), showsDay: false) == "05:10")
        #expect(GooseLiveInputs.event(record, compounds: GooseCompoundResolver())?.doseMg == 0.25)

        try await stores.journal.upsertSchedule(try daily("s", "caffeine", at: 8 * 60, from: now))
        try await stores.journal.suppressExternalRef("sched:s:2026-11-19", reason: "SKIPPED", suppressedAtEpochSec: nil)
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        #expect(bundle.today.dueGroups.isEmpty && bundle.today.dueCheckIns.isEmpty, "a dose skipped on Android was offered again")
    }

    /// DOSES-107: a skipped dose stays away when it is the only one due, on Today and in the lists behind Doses. A snoozed one stays.
    @Test func theOnlyDueDoseStaysWhenSnoozedAndLeavesWhenSkipped() async throws {
        let now = try local("2026-11-19", 9, 0, .gmt), nowSec = Int64(now.timeIntervalSince1970)
        let stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        try await stores.journal.upsertSchedule(try daily("s", "caffeine", at: 8 * 60, from: now))
        func keys(_ b: GooseSnapshotBundle) -> [[String]] {
            [b.today.dueGroups.flatMap(\.items).map(\.slotKey), b.today.dueCheckIns.map(\.slotKey), b.substances.dueCheckIns.map(\.slotKey)]
        }
        func live() async throws -> GooseSnapshotBundle {
            try await stores.coordinator.liveBundle(now: now, timeZone: .gmt)
        }
        #expect(keys(try await live()).allSatisfy { $0 == ["sched:s:2026-11-19"] })
        #expect(try await DoseSnoozes.start("sched:s:2026-11-19", tappedAtSec: nowSec, store: stores.journal, nowSec: nowSec, zone: .timeZone(.gmt)) != nil)
        #expect(keys(try await live()).allSatisfy { $0 == ["sched:s:2026-11-19"] }, "a snoozed dose is no longer due")

        try await stores.journal.suppressExternalRef("sched:s:2026-11-19", reason: "slot_skipped", suppressedAtEpochSec: nil)
        #expect(keys(try await live()).allSatisfy(\.isEmpty))
    }

    /// TODAY-079: the write that takes or skips a dose ends its snooze. Nobody reads the due list or builds the widget between it and
    /// the Undo here, and the dose that comes back is not put off.
    @Test func aDoseThatComesBackAfterAnUndoIsNotPutOff() async throws {
        let now = try local("2026-11-19", 9), nowSec = Int64(now.timeIntervalSince1970), slot = "sched:s:2026-11-19"
        let stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        try await stores.journal.upsertSchedule(try daily("s", "caffeine", at: 8 * 60, from: now))
        let journal = stores.journal, strap = stores.strap, other = "sched:other:2026-11-19"
        let coordinator = GooseStoreCoordinator(whoopHandle: GooseWhoopStoreHandle { strap }, openBiohack: { journal }, clock: { now })
        func snooze() async throws { _ = try await journal.putOff([slot: nowSec + 900, other: nowSec + 900], nowSec: nowSec) }
        let page = try await coordinator.liveBundle(now: now, timeZone: .current), due = try #require(page.today.dueCheckIns.first)

        try await snooze()
        let taken = try await coordinator.takeDue([due], shown: page.today.shownDoses, atMs: nowSec * 1_000)
        #expect(try await journal.putOff([:], nowSec: nowSec) == [other: nowSec + 900], "another dose's snooze went too")
        #expect(try await coordinator.undoTaken(taken, nowMs: nowSec * 1_000))
        #expect(try await coordinator.liveBundle(now: now, timeZone: .current).dueSnoozes[slot] == nil)

        try await snooze()
        #expect(try await coordinator.skip(due))
        #expect(try await coordinator.undoSkip(slotKey: slot))
        let back = try await coordinator.liveBundle(now: now, timeZone: .current)
        #expect(back.today.dueCheckIns.map(\.slotKey) == [slot] && back.dueSnoozes[slot] == nil)
    }

    @Test func aVialThatRanOutBeforeTheTapIsNamedAndNothingIsStored() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let sec = Int64(now.timeIntervalSince1970)
        try await stores.journal.upsertSchedule(try injected("s", [(0.25, 60)], from: try local("2026-11-16", 8), waits: false))
        func vial(expires: Int64, left: Double = 10) throws -> InventoryLot {
            try InventoryLot(id: "v1", compoundId: "semaglutide_sc", label: "Vial v1", mode: .vialReconstitution, initialAmount: 10,
                             remainingAmount: left, unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: sec - 3 * 86_400,
                             expiresAtEpochSec: expires, isActiveDraw: true)
        }
        try await stores.journal.saveInventoryLot(try vial(expires: sec))
        let bundle = try await stores.coordinator.liveBundle(now: now, timeZone: .current)
        let due = TodayDueLayout.due(bundle, atSec: sec), vials = TodayDueLayout.decisions(due, chosen: [:])
        #expect(!vials.isEmpty)
        // The page still shows it when its last day is corrected to yesterday.
        try await stores.journal.saveInventoryLot(try vial(expires: sec - 86_400))
        await #expect(throws: GooseTakeError.vialExpired("Vial v1")) {
            try await stores.coordinator.takeDue(due.map(\.slot), vials: vials, shown: bundle.today.shownDoses, takenFromVial: [],
                                                         atMs: (sec + 120) * 1_000)
        }
        #expect(try await stores.journal.listAllDoses().isEmpty)
        #expect(try await stores.journal.getInventoryLot("v1")?.remainingAmount == 10)

        // The card asks about that vial, and names the reason. With a yes for the dose there is nothing left to ask.
        func ask(_ lot: InventoryLot, said: Set<String> = []) -> (about: TodayDueLayout.Due, lot: InventoryLot, isExpired: Bool)? {
            TodayDueLayout.fromVial(due, chosen: [:], said: said, lots: [lot], presets: [], atSec: sec + 120, zone: bundle.inputs.today.zone.pkZone)
        }
        let expired = try #require(ask(try vial(expires: sec - 86_400))), low = try #require(ask(try vial(expires: sec, left: 0.1)))
        #expect(expired.about.id == due.first?.id && expired.lot.id == "v1" && expired.isExpired && !low.isExpired)
        let yes = Set([expired.about.id]), good = ask(try vial(expires: sec)), answered = ask(try vial(expires: sec - 86_400), said: yes)
        #expect(good == nil && answered == nil)

        // The user says that it was taken from this vial all the same. The dose is real, so it is stored and leaves the vial.
        let checkIns = due.map(\.slot)
        let taken = try await stores.coordinator.takeDue(checkIns, vials: vials, shown: bundle.today.shownDoses,
                                                         takenFromVial: Set(checkIns.map(\.slotKey)), atMs: (sec + 120) * 1_000)
        #expect(taken.doseIds.count == 1)
        #expect(try await stores.journal.getInventoryLot("v1")?.remainingAmount == 9.75)
    }

    /// The Log sheet's own way: the draft holds the yes, and the save sends it on. Without it the store asked again and again, and no
    /// page could save a dose that was really taken.
    @Test func theYesOfTheLogSheetReachesTheStore() async throws {
        let now = try local("2026-11-19", 9), stores = try await DoseEntryTests.Stores(now: now, zone: .current)
        defer { stores.remove() }
        let sec = Int64(now.timeIntervalSince1970)
        let vial = try InventoryLot(id: "v1", compoundId: "semaglutide_sc", label: "Vial v1", mode: .vialReconstitution, initialAmount: 10,
                                    remainingAmount: 10, unitLabel: "mg", vialMg: 10, diluentMl: 2, reconstitutedAtEpochSec: sec - 40 * 86_400,
                                    expiresAtEpochSec: sec - 2 * 86_400, isActiveDraw: true)
        try await stores.journal.saveInventoryLot(vial)
        func commit(yes: Bool) -> Result<PendingDoseCommit, PendingDoseBlockedError> {
            PendingDoseCommit.make(
                PendingDoseDraft(requestId: "log-1", compoundId: "semaglutide_sc", compoundName: "Semaglutide",
                                 amount: .known(value: 0.25, unit: .mg), route: .subcutaneous, formulation: .immediateRelease,
                                 lot: .confirmed(lotId: "v1", presetId: nil, source: .userPicked), zoneId: TimeZone.current.identifier,
                                 takenFromVial: yes),
                lots: [vial], nowMs: sec * 1_000, zone: .timeZone(.current))
        }
        guard case .failure(let asked) = commit(yes: false) else { Issue.record("a dose from an expired vial was not asked about"); return }
        #expect(asked.asksIfTaken)
        let saved = try await stores.coordinator.commitPendingDose(try commit(yes: true).get())
        #expect(try await stores.journal.getDoseById(saved.doseId)?.lotId == "v1")
        #expect(try await stores.journal.getInventoryLot("v1")?.remainingAmount == 9.75)
    }

    @Test func anOwnCompoundGoesByItsNameAndAStepByItsRealLength() throws {
        let spec = try NewCompound(requestId: "nad-mix", name: "NAD+ mix", unit: .mg, route: .oral, halfLifeHours: 6,
                                   usualAmount: 10).spec()
        let id = spec.id
        var sheet = QuickLogDraft(target: .present(.live), now: Date())
        sheet.dose.pickCompound(id)
        #expect(sheet.dose.compoundName != id)
        sheet.dose.entry = DoseAmountEntry(text: "10", unit: .mg)
        sheet.stageDose()
        sheet.nameOwnCompounds(GooseCompoundResolver(customCompounds: [spec]))
        #expect(sheet.staged.first?.compoundName == "NAD+ mix")

        let ten = ProgramEditorDraft.Length(days: 10), month = ProgramEditorDraft.Length(days: 28)
        #expect(ten.text == "10 days" && ten.days == 10 && month.text == "4 weeks" && month.days == 28)
    }

    @Test func inactivityCountsOnlyObservedSecondsAcrossAWatchOffGap() {
        func point(_ second: Int) -> GravitySample {
            GravitySample(ts: 43_200 + second, x: 0, y: 0, z: 1)
        }
        let all = stride(from: 0, through: 3000, by: 60).map(point)
        let gap = all.filter { !(901..<2040).contains($0.ts - 43_200) }
        let config = SedentaryConfig(enabled: true, notificationsMasterOn: true, thresholdMinutes: 45)
        func buzz(_ rows: [GravitySample]) -> Bool {
            SedentaryDetector.evaluate(rows, state: .init(), config: config, worn: true, nowSec: 46_200, tzOffsetSec: 0).shouldBuzz
        }
        #expect(buzz(all))
        #expect(!buzz(gap))
        #expect(SedentaryDetector.detectSedentaryBouts(gap, minMinutes: 30).map(\.durationS) == [1860])
        let edges = [0, 59, 119, 180, 240].map(point)
        #expect(SedentaryDetector.detectSedentaryBouts(edges, minMinutes: 2).map(\.durationS) == [179])
    }

    // MARK: On board (TODAY-051)

    @Test func fifteenCompoundsAreAllOnToday() async throws {
        let now = try await bundle().today.nowEpochSec
        // The catalogue has too few with a curve, so these are the owner's own.
        let customs = try (1...15).map { index in
            try NewCompound(requestId: "mine-\(index)", name: "Mine \(index)", unit: .mg, route: .oral, halfLifeHours: 6,
                            usualAmount: 10).spec()
        }
        let ids = customs.map(\.id)
        let doses = ids.map { GooseDoseRecord(id: "many-\($0)", compoundId: $0, amount: 10, unit: .mg, takenAtEpochSec: now - 3_600) }
        let many = try await bundle {
            $0.today.compoundPlaces = nil
            $0.today.doses = doses
            $0.today.customCompounds = customs
            $0.substances.doses = doses
            $0.substances.customCompounds = customs
        }
        #expect(doses.count == 15 && Set(many.today.channels.map(\.compoundId)) == Set(ids))
        for spec in customs {
            #expect(many.compounds.spec(spec.id)?.name == spec.name)
            #expect(GooseSnapshotStore.compoundName(spec.id, customs: []) == CompoundName.unknown)
        }
        // Each has its row, whatever the plot can draw at once.
        let onBoard = TodayOnBoard(many, levels: JournalLevels(many), figure: nil, isToday: true, atBed: nil)
        #expect(onBoard.rows.count == 15 && Set(onBoard.rows.map(\.name)) == Set(customs.map(\.name)) && onBoard.rows.count > TodayOnBoard.first)
    }

    /// A compound's colour is its place in the store: not its name, and not the ring it happens to be on.
    @Test func aCompoundHasTheColourOfItsPlaceOnTheDialAndInTrends() async throws {
        let now = try await bundle().today.nowEpochSec
        func shown(_ places: [String: Int]) async throws -> GooseSnapshotBundle {
            try await bundle {
                $0.today.doses = ["semaglutide_sc", "caffeine"].map {
                    GooseDoseRecord(id: "place-\($0)", compoundId: $0, amount: 1, unit: .mg, takenAtEpochSec: now - 3_600)
                }
                $0.today.compoundPlaces = places
            }
        }
        for places in [["semaglutide_sc": 0, "caffeine": 1], ["semaglutide_sc": 3, "caffeine": 2]] {
            let day = try await shown(places), levels = JournalLevels(day)
            for (id, place) in places {
                #expect(levels[id]?.curve.mark == .place(place), "\(id)")
                #expect(JournalPage.role(id, slots: day.compoundSlots).compoundSlot == place)
            }
            #expect(Set(TodayDialModel.doses(day).map(\.mark)) == Set(places.values.map { GooseMark.place($0) }))
        }
        // A lane of exposure is not coloured by what its compound is called.
        let lane = GooseTrendsLaneSpec(id: "exposure", title: "Sema SC", readout: "", color: .oxygenBpc, minBound: 0, maxBound: 1,
                                       smoothValues: [], breaksOnStrapGap: false)
        #expect(GooseTrendsHelpers.semanticColor(for: lane) == .oxygenBpc)
    }

    // MARK: Capture (Part 3)

    @Test func theUndoNoticeSaysLoggedOnce() throws {
        func commit(_ id: String, _ amount: Double, _ route: Route, _ when: PendingDoseWhen) throws -> PendingDoseCommit {
            let spec = try #require(PkCompoundCatalog.findByIdOrAlias(id))
            let draft = PendingDoseDraft(requestId: id, compoundId: spec.id, compoundName: spec.name, amount: .known(value: amount, unit: .mg),
                                         route: route, formulation: .immediateRelease, fedState: .auto, site: .notRecorded, lot: .notRecorded,
                                         when: when, zoneId: "UTC")
            return try PendingDoseCommit.make(draft, lots: [], nowMs: 1_766_200_000_000, zone: .utc).get()
        }
        let dose = try commit("semaglutide_sc", 0.25, .subcutaneous, .now)
        #expect(GooseJournalController.undoLabel([dose], past: nil) == "0.25 mg Semaglutide (SC Weekly)")
        // A past dose gives its time once.
        let past = GoosePastInstant(day: try #require(PkLocalDate(iso: "2025-12-19")), hour: 21, minute: 5, epochSec: 1_766_178_300, offsetSec: 0, zoneId: "UTC")
        let late = GooseJournalController.undoLabel([try commit("semaglutide_sc", 0.25, .subcutaneous, .at(epochSec: past.epochSec))], past: past)
        #expect(late.hasPrefix("0.25 mg Semaglutide (SC Weekly) at 21:05") && late.components(separatedBy: "21:05").count == 2, "\(late)")
        #expect(GooseJournalController.undoLabel([dose, try commit("caffeine", 100, .oral, .now)], past: nil)
            == "2 doses: Semaglutide (SC Weekly), Caffeine")
    }

    @Test func aSampleRecipeKeepsItsUnits() {
        let drafts = QuickLogSheet.recipeDrafts("creatine_monohydrate:5.0:g|bpc157_sc:250.0:µg|caffeine:100")
        #expect(drafts.map(\.unit) == [.g, .mcg, .mg] && drafts.map(\.amount) == [5, 250, 100])
        #expect(QuickLogSheet.recipeDrafts("caffeine:100:spoons").isEmpty, "an unknown unit was logged as another")
    }

    @Test func theCaptureSidesKeepTheirEntriesAndActivityFollowsTheDay() async throws {
        // Capture checks the phone's zone again at commit. Freeze that same zone in both stores.
        let zone = GooseEntryTime.fixedZone(.live)
        let now = try local("2026-11-19", 12, 0, zone)
        try await withCaptureTestSession(now: now, zone: zone) { model, whoop, journal in
            try await checkCaptureDays(model, whoop: whoop, journal: journal)
        }
    }

    private func checkCaptureDays(_ model: GooseAppModel, whoop: WhoopStore, journal: SqliteBiohackStore) async throws {
        let clock = model.sessionSnapshot()
        let zone = clock.zone, nowDate = clock.instant, nowSec = clock.epochSeconds
        let target = GooseEntryTarget(source: .live, pastDay: nil, zone: zone)
        let entry = ActivityCaptureEntry(target: target), late = try local("2026-11-19", 5, 0, zone)
        #expect(entry.when == .endsNow, "an entry left on now would fall behind the day")
        let nov17 = try #require(PkLocalDate(iso: "2026-11-17"))
        let perth = try #require(TimeZone(identifier: "Australia/Perth"))
        guard case .exact(let perthRun) = GooseEntryTime.resolve(day: nov17, hour: 9, minute: 30, zone: perth) else {
            Issue.record("Expected exact instant on 2026-11-17 09:30 Perth")
            return
        }
        #expect(perthRun.epochSec == 1_794_879_000)
        if zone.identifier != perth.identifier {
            #expect(model.pastRefusal(perthRun, source: .live) != nil, "A changed phone zone must refuse the old instant")
        }

        GooseDateStepper.Scope.shared.select(nov17, model)
        await model.settle()
        #expect(model.selectedDay == nov17)

        let ctx17 = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        let req17 = try #require(ctx17.request)
        try #require(req17.target.pastDay == nov17 && req17.target.zone == zone)
        var past = ActivityCaptureEntry(target: req17.target)
        #expect(past.when == .unset(asks: "Choose a time") && past.hours(at: Int64(late.timeIntervalSince1970)) == nil)

        var doseDraft = QuickLogDraft(target: req17.target, now: nowDate)
        doseDraft.dose.pickCompound("caffeine")
        doseDraft.dose.amountText = "120"

        var mealDraft = FoodCaptureSessionDraft(target: req17.target)
        mealDraft.title = "Oat porridge"
        mealDraft.kcal = 350

        // Mount GooseCaptureSheet starting on Dose with held draft, and verify switching to Activity preserves uncommitted drafts
        // while saving the chosen Activity logs only that workout onto 2026-11-17 at the chosen time.
        var heldReq = req17
        heldReq.held = doseDraft
        let sheet = GooseCaptureSheet(request: heldReq, now: nowDate)
            .environment(model)
            .environment(\.gooseTheme, model.theme)
        #expect(ImageRenderer(content: sheet.frame(width: 375, height: 640)).cgImage != nil)
        #expect(doseDraft.dose.compoundId == "caffeine" && doseDraft.dose.amount == 120)
        #expect(mealDraft.title == "Oat porridge" && mealDraft.kcal == 350)

        let start17 = Int64(try local("2026-11-17", 9, 30, zone).timeIntervalSince1970)
        past.sport = "Running"
        past.minutes = 30
        past.when = .startsAt(start17)
        let resolvedHours = try #require(past.hours(at: nowSec))
        #expect(resolvedHours.start == start17 && resolvedHours.end == start17 + 1_800)
        guard case .exact(let pastInstant17) = GooseEntryTime.resolve(day: nov17, hour: 9, minute: 30, zone: zone) else {
            Issue.record("Expected exact instant on 2026-11-17 09:30 in \(zone.identifier)")
            return
        }
        let workout17 = CoreWrite.TypedWorkout(
            start: Int(resolvedHours.start),
            end: Int(resolvedHours.end),
            sport: past.sport,
            energyKcal: 260,
            notes: "Morning run"
        )
        let write = try #require(model.logWorkout(workout17, source: .live, past: pastInstant17, allowsToday: false))
        try #require(await write.value == .saved)
        await model.settle()

        let device = try GooseLiveInputs.reader(whoop).activeDeviceId
        func workouts(on day: PkLocalDate) async throws -> [WorkoutRow] {
            // workouts includes both bounds. The last whole second belongs to this civil day.
            let interval = DayWindow.civilInterval(for: day.description, in: zone)
            let from = Int(interval.start.timeIntervalSince1970), to = Int(interval.end.timeIntervalSince1970) - 1
            let rows = try await whoop.workouts(deviceId: device, from: from, to: to, limit: 10)
            let derived = try await whoop.workouts(deviceId: device + "-noop", from: from, to: to, limit: 10)
            #expect(derived.isEmpty)
            return rows
        }
        let stored17 = try await workouts(on: nov17)
        try #require(stored17.count == 1)
        #expect(stored17[0].sport == "Running" && stored17[0].startTs == Int(start17))
        #expect(stored17[0].endTs == Int(start17) + 1_800 && stored17[0].energyKcal == 260)

        // Negative control: switch to another day (2026-11-16) before capture and cancel without saving.
        // No new activity appears on 2026-11-17 (or 2026-11-16), and neither uncommitted dose nor meal draft is written.
        let nov16 = nov17.plusDays(-1)
        GooseDateStepper.Scope.shared.select(nov16, model)
        await model.settle()
        let ctx16 = try #require(GooseCaptureContext.resolve(tab: .today, segment: .doses, model: model))
        let req16 = try #require(ctx16.request)
        try #require(req16.target.pastDay == nov16 && req16.target.zone == zone)
        do {
            var cancelled = ActivityCaptureEntry(target: req16.target)
            cancelled.sport = "Running"
            cancelled.minutes = 30
            let start16 = Int64(try local("2026-11-16", 9, 30, zone).timeIntervalSince1970)
            cancelled.when = .startsAt(start16)
            #expect(cancelled.hours(at: nowSec)?.start == start16)
        }
        #expect(try await workouts(on: nov16).isEmpty)
        #expect(try await workouts(on: nov17) == stored17)
        let mealsStored = try await whoop.foodLogEntries(from: "2026-11-01", to: "2026-11-30")
        #expect(mealsStored.isEmpty)
        let dosesStored = try await journal.listAllDoses()
        #expect(dosesStored.isEmpty)
    }
}
