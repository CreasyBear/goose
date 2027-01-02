import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import GRDB
import StrandCore
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

/// Journal: the Doses `Now` and `Programs` projections against the golden fixtures, the adherence grid's
/// states, Program Studio's records, the Vial Bench preview, and Behaviours' dose-derived answers. Every expectation is
/// on what the Core computed and the page projects; nothing here re-derives a curve, a draw or a step.
@MainActor
struct JournalContractTests {
    @Test func sampleUndoUsesUptimeForNewWritesAndSessionAgeForStoredReceipts() throws {
        let madeAtMs: Int64 = 1_600_000_000_000
        let now = GooseClock.sample(nowMs: madeAtMs + 6_000).commitInstant()
        let operation = UndoableOperation(id: "w1", kind: "workout.deleted", name: "Walk", counts: [:],
                                          madeAtMs: madeAtMs, endsAtMs: madeAtMs + 900_000)
        let removal = try JSONDecoder().decode(MealRemoval.self, from: Data("""
            {"id":"m1","sentence":"Deleted toast","madeAtMs":\(madeAtMs),"endsAtMs":\(madeAtMs + 900_000)}
            """.utf8))

        let before = SheetSpec.uptimeMs
        let fresh = try #require(GooseJournalController.stackReceipt(
            [(doseId: "d1", sentence: "Taken")], commits: [], past: nil, source: .demo, at: now
        ))
        let restored = [
            GooseUndoReceipt(deleted: operation, source: .demo, now: now),
            GooseUndoReceipt(changed: operation, source: .demo, now: now),
            GooseUndoReceipt(removal: removal, source: .demo, now: now),
        ]
        let after = SheetSpec.uptimeMs
        #expect(fresh.at == now)
        #expect((before...after).contains(fresh.uptimeMs))
        for receipt in restored {
            #expect((before...after).contains(receipt.uptimeMs + 6_000))
            #expect(RootTabView.undoDeadlineMs(for: receipt, uptimeMs: after) == nil)
        }
    }

    @Test func catalogRestoresBothPresetsAndResolvesAliasesOnce() throws {
        let hidden = JournalCatalogItem(canonical: "Did you feel stressed?", displayName: "Stress", kind: .bool,
                                        group: .behaviour, sortIndex: 5, hidden: true, custom: false)
        let custom = JournalCatalogItem(canonical: "Distance", displayName: "Walked", kind: .numeric(unitLabel: "km"),
                                        group: .health, sortIndex: 2, hidden: false, custom: true, aliases: ["Walk"])
        let saved = try JSONDecoder().decode([JournalCatalogItem].self, from: JSONEncoder().encode([hidden, custom]))
        let stock = JournalCatalog.resolve(imported: [], stored: [], profile: .full)
        #expect(Set(stock.map(\.id)).count == 13)
        #expect(stock.prefix(3).map(\.group) == [.nutrition, .nutrition, .lifestyle])
        #expect(Array(stock.dropFirst(3)).map(\.id) == JournalProfile.original.questions)
        for profile in [JournalProfile.original, .full] {
            let rows = JournalCatalog.resolve(imported: [" walk ", "Distance"], stored: saved, profile: profile)
            #expect(rows.first == custom)
            #expect(rows.count == profile.questions.count)
            #expect(!rows.contains(hidden))
            let all = JournalCatalog.resolve(imported: ["Walk"], stored: saved, profile: profile, includeHidden: true)
            #expect(all.map(\.id) == ["Distance"] + profile.questions)
            #expect(all.contains(hidden))
        }
    }

    private let send: Send = { _ in }

    private static var repoRoot: URL {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<3 { root.deleteLastPathComponent() }
        return root
    }

    private func fixture(_ id: String) throws -> GooseGoldenSnapshot {
        try GooseGoldenFixtureBoot.load(Self.repoRoot.appendingPathComponent("spec/golden-snapshots/\(id).json").path)
    }

    private func render<V: View>(_ view: V, width: CGFloat = 375) throws -> CGImage {
        try #require(ImageRenderer(content: view.frame(width: width).environment(\.colorScheme, .dark)).cgImage)
    }

    // MARK: - The nights with and without a dose

    /// What stands on "Levels against measurements": both sides on the outcome's own scale, once the core has enough nights.
    @Test func theNightsWithAndWithoutADoseAreDrawnOnTheirOwnScale() throws {
        func tab(_ with: Int) -> GooseDoseDetail.Tab {
            .init(metricKey: "hrv", label: "HRV", unit: "ms", interferometer: InterferometerSnapshot(
                with: (0..<with).map { 60 + Float($0 % 5) }, without: (0..<20).map { 50 + Float($0 % 5) }, polarity: .higherIsFavorable, adjusted: nil))
        }
        let spec = try #require(DoseNightsDistribution.plot(tab(20), gaps: 3, name: "Caffeine", tint: GooseSeriesTint(role: .coreFocus)))
        #expect(spec.isCalibrated && spec.gapCount == 3)
        #expect(spec.domainMin < 50 && spec.domainMax > 64 && spec.minAxisLabel.hasSuffix(" ms"))
        #expect(abs((spec.withMedian ?? 0) - 62) < 0.01 && abs((spec.withoutMedian ?? 0) - 52) < 0.01)
        #expect(spec.withJitterSamples.count == 20)
        // Too few for the core: no curve and no number.
        #expect(DoseNightsDistribution.plot(tab(13), gaps: 3, name: "Caffeine", tint: GooseSeriesTint(role: .coreFocus)) == nil)
    }

    // MARK: - The one level formatter

    /// The one shared level table. Every row is written the same way in Android's
    /// `JournalContractTest.theLevelFormatterPrintsTheSameStringsAsTheiPhone`, and the two must stay the same table:
    /// one number, one string, both phones. Both round the exact binary value half to even (here `%.*f`; on Android
    /// `BigDecimal`), so the near-ties below print one string too.
    private static let sharedLevelTable: [(Double, String)] = [
        (0, "0"),
        (0.00004, "<0.0001"),          // positive, but four decimals round it to zero: never printed as `0`
        (0.0163, "0.016"),             // two significant figures
        (0.016293526803, "0.016"),     // fixture 06's ethanol level at 21:30 for a 92 kg man
        (0.25, "0.25"),
        (0.5, "0.5"),                  // trailing zero dropped, the same way on both phones
        (0.96, "0.96"),
        (1.0, "1.0"),                  // from 1 to under 10, one decimal
        (9.36, "9.4"),
        (9.96, "10.0"),                // the branch is chosen by the value, not by what it rounds to
        (10, "10"),                    // 10 and above, no decimals
        (41.2, "41"),
        // Near-ties: rounded from the exact binary value, half to even, on both phones (`0.145` is 0.14499999...).
        (0.145, "0.14"),
        (0.205, "0.2"),
        (0.295, "0.29"),
        (1.15, "1.1"),
        (1.25, "1.2"),                 // an exact binary tie: half to even
        (2.25, "2.2"),                 // an exact binary tie: half to even
        (9.95, "9.9"),
        (0.995, "0.99"),
        (0.00015, "0.0001"),
        (12.5, "12"),                  // an exact binary tie: half to even
    ]

    @Test func theLevelFormatterPrintsTheSameStringsAsAndroid() {
        for (value, expected) in Self.sharedLevelTable {
            #expect(GooseFormat.level(value) == expected, "level(\(value))")
        }
        // The rule this exists for: a level above zero is never printed as zero, so the meter beside it stays lit.
        for (value, _) in Self.sharedLevelTable where value > 0 {
            #expect(!JournalPage.printsZero(GooseFormat.level(value)), "level(\(value)) prints as zero")
        }
        #expect(JournalPage.printsZero(GooseFormat.level(0)), "and exactly zero still prints zero")
        // Not finite is not a level either, and it must not reach a screen as `nan`.
        #expect(GooseFormat.level(.nan) == "0")
        #expect(GooseFormat.level(.infinity) == "0")
    }

    // MARK: - 00: zero compounds

    @Test func zeroCompoundsDrawOneCalmEmptyStateAndNoDummyCompound() throws {
        let golden = try fixture("00_zero_compounds")
        let bundle = GooseSnapshotBundle(golden: golden)
        let page = JournalDoses(bundle, chosen: nil)
        #expect(page.lanes(atBed: nil).isEmpty && page.inPlot.isEmpty && page.taken.isEmpty && page.last == nil)
        // A page with nothing on board has a dash with its reason, and never a zero.
        #expect(page.figure.shown == .missing(.notLogged))
        #expect(TodayDueLayout.due(bundle, atSec: bundle.today.nowEpochSec).isEmpty)
        #expect(JournalPage.programCards(bundle, golden: golden, schedules: []).isEmpty)
        #expect(JournalPage.adherence(bundle, golden: golden, schedules: []).days.isEmpty)
    }

    // MARK: - 01: twelve simultaneous compounds over five routes

    // MARK: - Adherence grid

    @Test func adherenceGridKeepsCompletePartialMissedAndPlannedApartAndNeverCountsTheFuture() throws {
        let zone = PkZone.utc
        let day0 = PkLocalDate(iso: "2026-03-01")!
        let start = day0.epochDay * 86_400
        // Read two days after the third day, which is expected to be missed: a day can be taken until 04:00 the next morning.
        let today = day0.plusDays(4)
        let now = today.epochDay * 86_400 + 12 * 3_600
        func schedule(_ id: String, _ compound: String) throws -> DoseSchedule {
            try GooseScheduleRecord(id: id, compoundId: compound, startEpochSec: start + 9 * 3_600, active: true,
                                    steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 90)])
                .schedule()
        }
        func dose(_ id: String, _ compound: String, day: Int64, scheduleId: String) throws -> DoseEvent {
            try DoseEvent(id, compound, compound, 100, start + day * 86_400 + 9 * 3_600 + 300, 6, scheduleId: scheduleId)
        }
        let schedules = [try schedule("a", "caffeine"), try schedule("b", "l_theanine")]
        let doses = [
            try dose("d0a", "caffeine", day: 0, scheduleId: "a"), try dose("d0b", "l_theanine", day: 0, scheduleId: "b"),
            try dose("d1a", "caffeine", day: 1, scheduleId: "a"),
            // Stamped on a future day: not taken yet, whoever wrote it.
            try dose("d5a", "caffeine", day: 5, scheduleId: "a"), try dose("d5b", "l_theanine", day: 5, scheduleId: "b"),
        ]
        let summary = try AdherenceCalendarEvaluator.evaluate(
            schedules: schedules, doses: doses, fromDayIso: day0.description, toDayIso: day0.plusDays(6).description,
            todayIso: today.description, nowEpochSec: now, zone: zone)
        let calendar = AdherenceCalendarSnapshot(summary, fromDayIso: day0.description, toDayIso: day0.plusDays(6).description)
        let states = calendar.days.map { AdherenceGridSpec(calendar: .single($0)).days.first?.state }
        #expect(states[0] == .complete && states[1] == .partial && states[2] == .missed, "\(states)")
        #expect(states[5] == .futurePlanned && states[6] == .futurePlanned, "\(states)")
        // Today, with its doses still open, is planned on the month's heatmap too, never missed.
        let heat = DosesCalendarScreen.heatmapSpec(calendar).states
        #expect(heat[2] == .missed && heat[4] == .future, "\(heat)")
        #expect(calendar.days[5].takenCount == 0, "a future dose counted as taken")
        // The page opens on today, and no day says the core's code for its state.
        #expect(DosesCalendarScreen.openingIndex(calendar.days, today: today.description)
            == calendar.days.firstIndex { $0.dayIso == today.description })
        #expect(Array(calendar.days.prefix(3)).map { DosesCalendarScreen.mark($0.stateCode)?.text } == ["Taken", "Part taken", "Missed"])
        #expect(calendar.totalTakenItems == 3, "\(calendar.totalTakenItems)")
        let grid = AdherenceGridSpec(calendar: calendar, action: CoreAction("adherence", "Day"))
        #expect(Set(grid.days.map(\.state)).isSuperset(of: [.complete, .partial, .missed, .futurePlanned]))
        #expect(try render(AdherenceGrid(spec: grid, send: send)).height > 0)

        // The fixtures: 01's Core calendar decodes to missed and complete days; 05 credits its 02:15 log (Perth) to the
        // biological day before, not the calendar day it was stamped on.
        let multi = try fixture("01_twelve_simultaneous_multi_route")
        let multiStates = Set(multi.adherenceSummary.days.compactMap { AdherenceGridSpec(calendar: .single($0)).days.first?.state })
        #expect(multiStates.isSuperset(of: [.missed, .complete]))
        let late = try fixture("05_late_night_0215_log")
        #expect(late.adherenceSummary.days.first { $0.dayIso == "2026-03-07" }?.unscheduledCount == 2)
        #expect(late.adherenceSummary.days.first { $0.dayIso == "2026-03-08" }?.unscheduledCount == 0)
        let perth = PkZone.timeZone(TimeZone(identifier: "Australia/Perth")!)
        let stamped = Int64(ISO8601DateFormatter().date(from: "2026-03-07T18:15:00Z")!.timeIntervalSince1970) // 02:15 local
        #expect(DoseDueSlots.logicalDay(nowSec: stamped, zone: perth).description == "2026-03-07")
        // The calendar's title wraps on two lines instead of truncating.
        #expect(DosesCalendarScreen.monthTitle("2026-12-18") == "December 2026")
    }

    // MARK: - Behaviours

    @Test func behavioursDeriveDoseAnswersOnceAndNeverAskForThemAgain() async throws {
        let tz = TimeZone(identifier: "Australia/Perth")!
        let zone = PkZone.timeZone(tz)
        func at(_ iso: String) -> Int64 { Int64(ISO8601DateFormatter().date(from: iso)!.timeIntervalSince1970) }
        var doses = [
            GooseDoseRecord(id: "c1", compoundId: "caffeine", amount: 200, unit: .mg, takenAtEpochSec: at("2026-03-07T01:00:00Z")),
            GooseDoseRecord(id: "c2", compoundId: "caffeine", amount: 100, unit: .mg, takenAtEpochSec: at("2026-03-07T05:30:00Z")),
            GooseDoseRecord(id: "m1", compoundId: "magnesium_glycinate", amount: 400, unit: .mg, takenAtEpochSec: at("2026-03-07T13:00:00Z")),
            // 02:15 the next morning in Perth: still the 7th's biological day.
            GooseDoseRecord(id: "e1", compoundId: "ethanol", amount: 14, unit: .g, takenAtEpochSec: at("2026-03-07T18:15:00Z")),
            GooseDoseRecord(id: "t1", compoundId: "testosterone_cyp_im", amount: 100, unit: .mg, takenAtEpochSec: at("2026-03-07T02:00:00Z")),
        ]
        let derived = BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(doses: doses), dayIso: "2026-03-07", zone: zone)
        #expect(derived.map(\.id) == ["caffeine", "alcohol", "magnesium"], "\(derived.map(\.id))")
        let caffeine = try #require(derived.first)
        #expect(caffeine.doseIds == ["c1", "c2"] && caffeine.formattedDetail(fallbackZone: zone) == "200 mg 09:00 · 100 mg 13:30")
        #expect(caffeine.provenance == "Auto from Doses")
        #expect(BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(doses: doses), dayIso: "2026-03-08", zone: zone).isEmpty)

        // Capture offset takes precedence over fallback zone when recorded on the dose (`DC-P3FBW-215`).
        let offsetDose = GooseDoseRecord(
            id: "c-offset",
            compoundId: "caffeine",
            amount: 150,
            unit: .mg,
            takenAtEpochSec: at("2026-03-07T22:30:00Z"),
            utcOffsetSeconds: 8 * 3_600
        )
        let offsetDerived = try #require(
            BehaviourDoseDerivation.derive(BehaviourDoseDerivation.intakes(doses: [offsetDose]), dayIso: "2026-03-08", zone: .utc).first
        )
        #expect(offsetDerived.formattedDetail(fallbackZone: .utc) == "150 mg 06:30")

        // Undoing the caffeine doses removes the derived answer and restores the manual question (`DC-P3FBW-215`).
        let fullSuppressed = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 1,
                sessionId: "behav-test",
                sourceRevision: 1,
                nowSec: at("2026-03-07T12:00:00Z"),
                dayISO: "2026-03-07",
                zoneID: "Australia/Perth",
                union13: false,
                importedKeys: ["Did you drink any alcohol?", "Cold plunge?", "Did you nap?"],
                storedKeys: ["Cold plunge?", "cold plunge?"],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: []
            ),
            doseIntakes: BehaviourDoseDerivation.intakes(doses: doses)
        )
        for question in ["Did you drink any alcohol?", "Did you take magnesium?", "Did you have caffeine late in the day?"] {
            #expect(!fullSuppressed.orderedIds.contains(JournalRead.normalize(question)), "\(question) is asked again")
        }
        #expect(fullSuppressed.orderedIds.filter { $0 == JournalRead.normalize("Cold plunge?") }.count == 1)
        #expect(fullSuppressed.orderedIds.contains(JournalRead.normalize("Did you nap?")))
        #expect(fullSuppressed.orderedIds.contains(JournalRead.normalize("Did you use a sauna?")))

        doses.removeAll { $0.compoundId == "caffeine" }
        let afterCaffeineRemoved = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 2,
                sessionId: "behav-test",
                sourceRevision: 2,
                nowSec: at("2026-03-07T12:00:00Z"),
                dayISO: "2026-03-07",
                zoneID: "Australia/Perth",
                union13: false,
                importedKeys: [],
                storedKeys: ["Cold plunge?"],
                nativeKeys: ["Did you have caffeine late in the day?", "Cold plunge?"],
                numericAnswers: [1.0, 1.0],
                doseIds: []
            ),
            doseIntakes: BehaviourDoseDerivation.intakes(doses: doses)
        )
        #expect(!afterCaffeineRemoved.derivedIds.contains("caffeine"))
        let caffeineIdx = try #require(
            afterCaffeineRemoved.orderedIds.firstIndex(of: JournalRead.normalize("Did you have caffeine late in the day?"))
        )
        let customIdx = try #require(
            afterCaffeineRemoved.orderedIds.firstIndex(of: JournalRead.normalize("Cold plunge?"))
        )
        #expect(afterCaffeineRemoved.answers[caffeineIdx] == 1.0)
        #expect(afterCaffeineRemoved.answers[customIdx] == 1.0)

        // The 14th Behaviour Rule (`2026-12-22T21:00 Australia/Perth`): 13 starters + 3 native keys - 2 matching doses = 14 visible,
        // 3 answered (negative 'No' counts as answered), 'Daily note' excluded, ordinal 14 = "Late meal, after 20:00".
        let perthSampleDay = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 3,
                sessionId: "perth-sample",
                sourceRevision: 1,
                nowSec: at("2026-12-22T13:00:00Z"),
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                union13: true,
                importedKeys: [],
                storedKeys: [],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: []
            ),
            nativeEntries: [
                JournalEntry(day: "2026-12-22", question: "Ate breakfast", answeredYes: true, notes: nil),
                JournalEntry(day: "2026-12-22", question: "Daylight before noon", answeredYes: true, notes: nil),
                JournalEntry(day: "2026-12-22", question: "Late meal, after 20:00", answeredYes: false, notes: nil),
                JournalEntry(day: "2026-12-22", question: "Daily note", answeredYes: true, notes: "Steady training day"),
            ],
            doseIntakes: [
                BehaviourDoseDerivation.Intake(id: "d-caff", compoundId: "caffeine", takenAtEpochSec: at("2026-12-22T01:00:00Z")),
                BehaviourDoseDerivation.Intake(id: "d-mag", compoundId: "magnesium_glycinate", takenAtEpochSec: at("2026-12-22T12:00:00Z")),
            ]
        )
        #expect(perthSampleDay.total == 14 && perthSampleDay.answered == 3)
        #expect(perthSampleDay.derivedIds == ["caffeine", "magnesium"])
        #expect(perthSampleDay.orderedIds.contains(JournalRead.normalize("Did you drink any alcohol?")))
        #expect(!perthSampleDay.orderedIds.contains(JournalRead.normalize("Daily note")))
        #expect(Array(perthSampleDay.labels.suffix(3)) == ["Ate breakfast", "Daylight before noon", "Late meal, after 20:00"])
        #expect(perthSampleDay.orderedIds[13] == "late meal, after 20:00")
        let lateMealIndex = 13
        #expect(perthSampleDay.answers[lateMealIndex] == 0.0)

        // Round-trip 10-preset vs 13-union, typed numeric aliases, hidden items, and custom records in SqliteBiohackStore (never UserDefaults).
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(at("2026-12-22T13:00:00Z"))))
        defer { stores.remove() }
        let defaultsBefore = Set(UserDefaults.standard.dictionaryRepresentation().keys)

        let customRecord = try CustomBehaviourRecord(
            id: "cb-sunlight",
            title: "Sunlight before 09:00?",
            prompt: "Sunlight before 09:00?",
            createdAtEpochSec: at("2026-12-22T01:00:00Z"),
            updatedAtEpochSec: at("2026-12-22T01:00:00Z")
        )
        let hiddenStress = JournalCatalogItem(
            canonical: "Did you feel stressed?",
            displayName: "Stress",
            kind: .bool,
            group: .behaviour,
            sortIndex: 0,
            hidden: true,
            custom: false
        )
        let numericDistance = JournalCatalogItem(
            canonical: "Distance",
            displayName: "Walked",
            kind: .numeric(unitLabel: "km"),
            group: .health,
            sortIndex: 1,
            hidden: false,
            custom: true,
            aliases: ["Walk"]
        )
        let checkInReceipt = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "behav-store",
                generation: 4,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "op-custom-and-walk",
                expectedRevision: 0,
                draftId: "",
                canonicalIds: []
            ),
            strap: stores.strap,
            journal: stores.journal,
            changes: [
                .addCustom(customRecord),
                .numeric(question: "Walk", value: 5.5),
            ],
            storedCatalog: [hiddenStress, numericDistance]
        )
        #expect(checkInReceipt.committed == ["Sunlight before 09:00?", "Distance"] && checkInReceipt.unapplied.isEmpty)
        #expect(Set(UserDefaults.standard.dictionaryRepresentation().keys) == defaultsBefore)
        #expect(try await stores.journal.listCustomBehaviours(activeOnly: true).map(\.title) == ["Sunlight before 09:00?"])

        let preset10 = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 5,
                sessionId: "behav-store",
                sourceRevision: 0,
                nowSec: at("2026-12-22T13:00:00Z"),
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                union13: false,
                importedKeys: [" walk "],
                storedKeys: [],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: []
            ),
            strap: stores.strap,
            journal: stores.journal,
            storedCatalog: [hiddenStress, numericDistance]
        )
        let union13 = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 6,
                sessionId: "behav-store",
                sourceRevision: 0,
                nowSec: at("2026-12-22T13:00:00Z"),
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                union13: true,
                importedKeys: [" walk "],
                storedKeys: [],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: []
            ),
            strap: stores.strap,
            journal: stores.journal,
            storedCatalog: [hiddenStress, numericDistance]
        )
        // 10-preset minus 1 hidden + 1 aliased numeric + 1 SQLite custom = 11; 13-union adds 3 nutrition/daylight starters = 14.
        #expect(preset10.total == 11 && union13.total == 14)
        #expect(union13.hiddenIds == [JournalRead.normalize("Did you feel stressed?")])
        #expect(!union13.orderedIds.contains(JournalRead.normalize("Did you feel stressed?")))
        let distanceIdx = try #require(union13.orderedIds.firstIndex(of: "distance"))
        #expect(union13.labels[distanceIdx] == "Walked" && union13.answers[distanceIdx] == 5.5)
        #expect(union13.orderedIds.contains(JournalRead.normalize("Sunlight before 09:00?")))
    }

    @Test func behaviourHistoryCountsDistinctAnswerDatesWithoutChangingToday() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: 1_798_000_000))
        defer { stores.remove() }
        let question = "Did you eat breakfast?"
        let source = JournalRead.nativeSource
        func read() async throws -> BehavioursProjection {
            try await GooseCore.behaviours(
                BehavioursRequest(generation: 1, sessionId: "answer-days", sourceRevision: 1, nowSec: 0,
                                  dayISO: anchor.description, zoneID: "Australia/Perth", union13: true,
                                  importedKeys: [], storedKeys: [], nativeKeys: [], numericAnswers: [], doseIds: []),
                strap: stores.strap, journal: stores.journal
            )
        }
        let today = [
            JournalEntry(day: anchor.description, question: question, answeredYes: true, notes: nil),
            JournalEntry(day: anchor.description, question: "Did you get daylight before noon?", answeredYes: true, notes: nil),
            JournalEntry(day: anchor.description, question: "Late meal, after 20:00", answeredYes: false, notes: nil),
        ]
        try await stores.strap.upsertJournal(today, deviceId: source)
        let one = try await read()
        #expect(one.answered == 3 && one.total == 14)
        #expect(presentBehaviours(one).answeredDays == 1)
        let previous = [1, 2, 4, 5, 6, 7, 8, 9, 11, 12, 13, 17, 18, 20, 21, 22, 25, 26, 28, 29, 30, 31]
        let history = previous.map { ago in
            JournalEntry(day: anchor.plusDays(-Int64(ago)).description, question: question,
                         answeredYes: ago.isMultiple(of: 2), notes: nil)
        }
        try await stores.strap.upsertJournal(history, deviceId: source)
        let many = try await read()
        #expect(many.answered == 3 && many.total == 14 && many.answers == one.answers)
        #expect(presentBehaviours(many).answeredDays == 23)
        #expect(presentBehaviours(many) != presentBehaviours(one))

        let skippedDay = anchor.plusDays(-45).description
        try await stores.strap.upsertJournal([
            JournalEntry(day: skippedDay, question: question, answeredYes: false, notes: nil),
            JournalEntry(day: skippedDay, question: "Daily note", answeredYes: true, notes: "Synthetic note"),
            JournalEntry(day: anchor.plusDays(-365).description, question: question, answeredYes: true, notes: nil),
            JournalEntry(day: anchor.plusDays(1).description, question: question, answeredYes: true, notes: nil),
        ], deviceId: source)
        let withNo = try await read()
        #expect(withNo != many)
        #expect(withNo.answeredDays == 24)
        try await stores.strap.deleteJournal(deviceId: source, day: skippedDay, question: question)
        let cleared = try await read()
        #expect(cleared == many)
        try await stores.strap.upsertJournal([
            JournalEntry(day: anchor.plusDays(-364).description, question: question, answeredYes: false, notes: nil)
        ], deviceId: source)
        let boundary = try await read()
        #expect(boundary.answeredDays == 24)
    }

    @Test func behaviourImpactUsesOnlyThe365DatesEndingOnTheSelectedDay() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let now: Int64 = 1_797_944_400
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        // The seventh prior reading for wake -358 lies just outside today's window.
        // Moving the end back one day admits it. A No answer leaves its own day in the baseline.
        let readings = (-365 ... -358).map { offset in
            DailyMetric(day: anchor.plusDays(Int64(offset)).description, totalSleepMin: nil, efficiency: nil,
                        deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil,
                        avgHrv: offset == -358 ? 76 : 60, recovery: nil, strain: nil, exerciseCount: nil)
        }
        let answer = JournalEntry(day: anchor.plusDays(-359).description, question: "Synthetic evening",
                                  answeredYes: false, notes: nil)
        _ = try await stores.strap.upsertDailyMetrics(readings, deviceId: "my-whoop")
        _ = try await stores.strap.upsertJournal([answer], deviceId: JournalRead.nativeSource)
        for end in [anchor.plusDays(-1), anchor] {
            let request = BehaviourImpactRequest(
                generation: 1, sessionId: "window", sourceRevision: 0, nowSec: now,
                dayISO: end.description, zoneID: "Australia/Perth", questionId: answer.question,
                outcome: "HRV", lagDays: 1, cohortIds: []
            )
            let stored = try await GooseCore.behaviourImpact(request, strap: stores.strap, journal: stores.journal)
            let supplied = try await GooseCore.behaviourImpact(request, entries: [answer], days: readings.map {
                TrendsInputs.Day(dayIso: $0.day, hrvMs: $0.avgHrv)
            })
            for result in [stored, supplied] {
                #expect(result.comparison == (end == anchor ? 0 : 1))
                #expect(result.exposed == 0 && result.effect == nil)
                #expect(result.dayISO == end.description && result.lagDays == 1)
            }
        }
    }

    @Test func behaviourImpactPreservesWhichDayWasMeasuredBelowThreshold() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let question = "Did you eat breakfast?"
        let answer = anchor.plusDays(-2)
        let entry = JournalEntry(day: answer.description, question: question, answeredYes: true, notes: nil)
        for outcome in ["HRV", "Resting HR", "Recovery", "Sleep"] {
            let request = BehaviourImpactRequest(
                generation: 1, sessionId: "interval", sourceRevision: 1, nowSec: 0,
                dayISO: anchor.description, zoneID: "Australia/Perth", questionId: question,
                outcome: outcome, lagDays: 0, cohortIds: []
            )
            // Only Tuesday's wake can describe Monday's answer, even with no other readings.
            for lag in 0...2 {
                let days = (Array(-9 ... -3) + [lag]).map { offset in
                    TrendsInputs.Day(dayIso: answer.plusDays(Int64(offset)).description,
                                     hrvMs: 65, restingHrBpm: 55, sleepMinutes: 430, recoveryPct: 75)
                }
                let projected = try await GooseCore.behaviourImpact(request, entries: [entry], days: days)
                #expect(projected.exposed == (lag == 1 ? 1 : 0) && projected.comparison == 0)
                #expect(projected.effect == nil && projected.dayISO == anchor.description)
                #expect(projected.lagDays == 1 && presentBehaviourImpact(projected).lagDays == 1)
            }
        }
    }

    @Test func behaviourImpactIgnoresStrongerAdjacentSignalsAndRequiresBothArms() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let question = "Synthetic evening"
        let request = BehaviourImpactRequest(
            generation: 1, sessionId: "interval", sourceRevision: 1, nowSec: 0,
            dayISO: anchor.description, zoneID: "Australia/Perth", questionId: question,
            outcome: "HRV", lagDays: 2, cohortIds: []
        )
        var entries: [JournalEntry] = []
        var days = (-90 ... -81).map { TrendsInputs.Day(dayIso: anchor.plusDays(Int64($0)).description, hrvMs: 60) }
        for index in 0..<20 {
            let day = anchor.plusDays(Int64(index * 4 - 80))
            let yes = index.isMultiple(of: 2)
            entries.append(JournalEntry(day: day.description, question: question, answeredYes: yes, notes: nil))
            let misleading = yes ? 95.0 : 25.0
            let next = (yes ? 54.0 : 66.0) + Double(index % 3)
            for (lag, value) in [misleading, next, misleading, 60.0].enumerated() {
                days.append(TrendsInputs.Day(dayIso: day.plusDays(Int64(lag)).description, hrvMs: value))
            }
        }
        let full = try await GooseCore.behaviourImpact(request, entries: entries, days: days)
        #expect(full.lagDays == 1 && full.exposed == 10 && full.comparison == 10)
        let effect = try #require(full.effect)
        #expect(effect < 0)
        #expect(full.trialEligible)
        let missingNo = days.filter { $0.dayIso != anchor.plusDays(-3).description }
        let sparse = try await GooseCore.behaviourImpact(request, entries: entries, days: missingNo)
        #expect(sparse.exposed == 10 && sparse.comparison == 9 && sparse.lagDays == 1)
        #expect(sparse.effect == nil && !sparse.trialEligible)
        for offset: Int64 in [-8, -7] {
            let excluded = try await GooseCore.behaviourImpact(
                request, entries: entries, days: days, excluding: [anchor.plusDays(offset).description]
            )
            #expect(excluded.exposed == 9 && excluded.comparison == 10 && excluded.excluded == 1)
            #expect(excluded.effect == nil && !excluded.trialEligible)
        }
    }

    @Test func behaviourImpactKeepsMeasuredWakesUnderSparseComputedDays() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let now = Date(timeIntervalSince1970: 1_797_941_600)
        let stores = try await DoseEntryTests.Stores(now: now)
        defer { stores.remove() }
        let question = "Synthetic evening"
        // Exercise the real import so the 22 Dec journal key has a known 21 Dec onset.
        let folder = stores.directory.appendingPathComponent("export")
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        try """
        Cycle start time,Cycle end time,Cycle timezone,Wake onset,Heart rate variability (ms)
        2026-12-21 22:00:00,2026-12-22 22:00:00,UTC+08:00,2026-12-22 06:00:00,70
        """.write(to: folder.appendingPathComponent("physiological_cycles.csv"), atomically: true, encoding: .utf8)
        try """
        Cycle start time,Cycle timezone,Question text,Answered yes,Notes
        2026-12-21 22:00:00,UTC+08:00,\(question),No,
        """.write(to: folder.appendingPathComponent("journal_entries.csv"), atomically: true, encoding: .utf8)
        _ = try await WhoopImporter.importExport(url: folder, into: stores.strap, deviceId: "my-whoop")
        func metric(_ offset: Int, measured: Bool) -> DailyMetric {
            DailyMetric(day: anchor.plusDays(Int64(offset)).description,
                        totalSleepMin: measured ? 420 : nil, efficiency: nil, deepMin: nil,
                        remMin: nil, lightMin: nil, disturbances: nil, restingHr: measured ? 54 : nil,
                        avgHrv: measured ? 70 : nil, recovery: measured ? 65 : nil,
                        strain: measured ? nil : 4, exerciseCount: nil)
        }
        _ = try await stores.strap.upsertDailyMetrics(
            (-15 ... 0).filter { $0 != -4 }.map { metric($0, measured: true) }, deviceId: "my-whoop"
        )
        _ = try await stores.strap.upsertDailyMetrics(
            (-4 ... 0).map { metric($0, measured: false) }, deviceId: "my-whoop-noop"
        )
        // Native answers on 17–20 Dec. No reading on 18 Dec. The imported answer is already
        // keyed to its 22 Dec wake. It must neither be lost nor shift forward to the 23rd.
        _ = try await stores.strap.upsertJournal((-5 ... -2).map {
            JournalEntry(day: anchor.plusDays(Int64($0)).description, question: question,
                         answeredYes: $0.isMultiple(of: 2), notes: nil)
        }, deviceId: JournalRead.nativeSource)
        for outcome in ["HRV", "Resting HR", "Recovery", "Sleep"] {
            let request = BehaviourImpactRequest(
                generation: 1, sessionId: "sparse", sourceRevision: 0, nowSec: Int64(now.timeIntervalSince1970),
                dayISO: anchor.description, zoneID: "Australia/Perth", questionId: question,
                outcome: outcome, lagDays: 1, cohortIds: []
            )
            let result = try await GooseCore.behaviourImpact(request, strap: stores.strap, journal: stores.journal)
            #expect(result.exposed == 2 && result.comparison == 2)
            #expect(result.lagDays == 1 && result.effect == nil && !result.trialEligible)
        }
    }

    @Test func behaviourImpactWithholdsEffectAtNineOfTenAndDisclosesAtTenOfTen() async throws {
        let anchor = PkLocalDate(iso: "2026-12-22")!
        let question = "Late meal, after 20:00"
        // 17 'No' nights (7 causal baseline warm-up + 10 non-abstained 'No' residuals) followed by 10 'Yes' nights.
        let allDays = (0..<27).map { offset -> TrendsInputs.Day in
            let dayIso = anchor.plusDays(Int64(offset - 26)).description
            let isLateMeal = offset >= 17
            return TrendsInputs.Day(
                dayIso: dayIso,
                hrvMs: (isLateMeal ? 48.0 : 64.0) + Double(offset % 3),
                sleepMinutes: (isLateMeal ? 390.0 : 450.0) + Double(offset % 5),
                recoveryPct: (isLateMeal ? 44.0 : 78.0) + Double(offset % 3)
            )
        }
        let allEntries = allDays.indices.map { offset in
            JournalEntry(day: anchor.plusDays(Int64(offset - 27)).description, question: question,
                         answeredYes: offset >= 17, notes: nil)
        }

        let withheldAtNine = try await GooseCore.behaviourImpact(
            BehaviourImpactRequest(
                generation: 1,
                sessionId: "impact-gate",
                sourceRevision: 1,
                nowSec: 0,
                dayISO: anchor.description,
                zoneID: "Australia/Perth",
                questionId: question,
                outcome: "HRV",
                lagDays: 0,
                cohortIds: []
            ),
            entries: Array(allEntries.dropLast()),
            days: Array(allDays.dropLast()),
            excluding: []
        )
        #expect(withheldAtNine.exposed == 9 && withheldAtNine.comparison == 10)
        #expect(withheldAtNine.effect == nil && withheldAtNine.lower == nil && withheldAtNine.upper == nil)
        #expect(withheldAtNine.adjustedP == nil && !withheldAtNine.trialEligible)
        #expect(withheldAtNine.disclosure == "Too few nights, 9 of 10")

        let disclosedAtTen = try await GooseCore.behaviourImpact(
            BehaviourImpactRequest(
                generation: 2,
                sessionId: "impact-gate",
                sourceRevision: 1,
                nowSec: 0,
                dayISO: anchor.description,
                zoneID: "Australia/Perth",
                questionId: question,
                outcome: "HRV",
                lagDays: 0,
                cohortIds: []
            ),
            entries: allEntries,
            days: allDays,
            excluding: []
        )
        #expect(disclosedAtTen.exposed == 10 && disclosedAtTen.comparison == 10)
        let effect = try #require(disclosedAtTen.effect)
        let lower = try #require(disclosedAtTen.lower)
        let upper = try #require(disclosedAtTen.upper)
        #expect(effect < -10.0 && lower <= effect && effect <= upper && disclosedAtTen.trialEligible)

        // Total 'Sleep' minutes discloses observational difference at 10/10 but holds trialEligible false (`DC-P3FBW-255`).
        let sleepAtTen = try await GooseCore.behaviourImpact(
            BehaviourImpactRequest(
                generation: 3,
                sessionId: "impact-gate",
                sourceRevision: 1,
                nowSec: 0,
                dayISO: anchor.description,
                zoneID: "Australia/Perth",
                questionId: question,
                outcome: "Sleep",
                lagDays: 0,
                cohortIds: []
            ),
            entries: allEntries,
            days: allDays,
            excluding: []
        )
        #expect(sleepAtTen.effect != nil && !sleepAtTen.trialEligible)
    }

    @Test func frozenTrialProtocolSurvivesOverrideAndRejectsStaleVersionMutations() async throws {
        let nowSec: Int64 = 1_766_400_000
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(nowSec)))
        defer { stores.remove() }

        let createFirst = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-gate",
                generation: 1,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "create-1",
                expectedRevision: 0,
                trialId: nil,
                protocolId: "Magnesium Glycinate",
                draftId: "create:Magnesium Glycinate|Evening magnesium lifts next-night HRV|400|HRV|Increase"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec
        )
        let rev1 = createFirst.revision
        #expect(createFirst.trialId == "T-101" && rev1 > 0)
        let preOverrideTrial = try #require(try await stores.journal.listTrials().first { $0.protocolSpec.trialId == "T-101" })
        let frozenSpecBeforeOverride = preOverrideTrial.protocolSpec
        try await TrialVersionGate.require(preOverrideTrial, expectedRevision: UInt64(rev1), in: stores.journal)

        // Override / supersede the running trial with a replacement protocol.
        let overrideReceipt = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-gate",
                generation: 2,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "create-2",
                expectedRevision: rev1,
                trialId: nil,
                protocolId: "Melatonin",
                draftId: "create:Melatonin|Low-dose melatonin shifts HRV|2|HRV|Increase"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec + 60
        )
        #expect(overrideReceipt.trialId == "T-102" && overrideReceipt.revision > rev1)

        // Frozen protocol of T-101 remains immutable after override while state transitions cleanly to INCONCLUSIVE.
        let storedTrials = try await stores.journal.listTrials()
        let supersededFirst = try #require(storedTrials.first { $0.protocolSpec.trialId == "T-101" })
        #expect(supersededFirst.protocolSpec == frozenSpecBeforeOverride)
        #expect(supersededFirst.state == .inconclusive)

        let projected = try await GooseCore.trials(
            TrialsRequest(
                generation: 3,
                sessionId: "trial-gate",
                sourceRevision: 0,
                nowSec: nowSec + 60,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                trialId: nil,
                findingId: nil
            ),
            strap: stores.strap,
            journal: stores.journal
        )
        #expect(projected.sourceRevision == overrideReceipt.revision)
        #expect(projected.trialIds == ["T-102", "T-101"])
        #expect(projected.phases == ["BASELINE", "INCONCLUSIVE"])

        // Stale pre-override trial record and stale revision are both rejected without mutating store revision.
        await #expect(throws: TrialVersionGate.Refusal.stale) {
            try await TrialVersionGate.require(preOverrideTrial, in: stores.journal)
        }
        await #expect(throws: TrialVersionGate.Refusal.stale) {
            _ = try await GooseCore.applyTrial(
                TrialCommand(
                    sessionId: "trial-gate",
                    generation: 4,
                    dayISO: "2026-12-22",
                    zoneID: "Australia/Perth",
                    operationId: "stale-observe",
                    expectedRevision: rev1,
                    trialId: "T-101",
                    protocolId: "Magnesium Glycinate",
                    draftId: "observe:62.0:taken"
                ),
                strap: stores.strap,
                journal: stores.journal,
                nowSec: nowSec + 120
            )
        }
        #expect(Int64(try await stores.journal.journalRevision()) == overrideReceipt.revision)
    }

    @Test func focusedTrialWithholdsConfoundedAndMissingEstimatesButKeepsMeasuredZero() async throws {
        let now: Int64 = 1_797_944_400
        var trial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-618", hypothesisId: "H-618", hypothesisStatement: "Synthetic", competingHypothesis: "No change",
            compound: "Cedar", doseMg: 200, timingRule: "Daily", primaryMetric: .hrvMs, expectedDirection: .increase,
            frozenAtEpochSec: 1_795_276_800)
        let request = TrialsRequest(generation: 1, sessionId: "synthetic", sourceRevision: 1, nowSec: now,
                                    dayISO: "2026-12-22", zoneID: "Australia/Perth", trialId: "T-618", findingId: nil)
        var evidence = EvidenceEntry(
            evidenceId: "E-619", trialId: "T-618", hypothesisId: "H-618", compound: "Cedar", doseMg: 200,
            primaryMetric: .hrvMs, expectedDirection: .increase, verdict: .confounded,
            effect: BlockBootstrapResult(metric: .hrvMs, pointEstimate: 59.36, ciLower95: 56.46, ciUpper95: 62.72,
                                         baselineMeanResidual: -22.14, activeMeanResidual: 37.22, baselineCount: 14,
                                         activeCount: 14, blockLengthDays: 3, bootstrapIterations: 2000, practicalThreshold: 3),
            adherencePct: 0, confounderOverlapPct: 0, observedConfounders: [], washoutCleanDays: 7,
            auditedAtEpochSec: now, rationale: "Adherence 0.0% fell below 80% pre-registered floor.")
        trial.state = .confounded
        trial.evidence = evidence
        let withheld = try await GooseCore.trials(request, trialRecords: [trial])
        #expect(withheld.delta == nil && withheld.lower == nil && withheld.upper == nil)

        trial.state = .inconclusive
        trial.evidence = nil
        evidence.verdict = .inconclusive
        evidence.adherencePct = 100
        evidence.rationale = "No usable baseline nights."
        evidence.effect.baselineCount = 0
        evidence.effect.pointEstimate = 0
        evidence.effect.ciLower95 = 0
        evidence.effect.ciUpper95 = 0
        let missing = try await GooseCore.trials(request, trialRecords: [trial], evidenceRecords: [evidence])
        #expect(missing.delta == nil && missing.lower == nil && missing.upper == nil)

        trial.state = .negative
        evidence.verdict = .negative
        evidence.rationale = "No increase."
        evidence.effect.baselineCount = 14
        evidence.effect.ciLower95 = -1
        evidence.effect.ciUpper95 = 1
        let measured = try await GooseCore.trials(request, trialRecords: [trial], evidenceRecords: [evidence])
        #expect(measured.delta == 0 && measured.lower == -1 && measured.upper == 1)
        evidence.trialId = "T-617"
        trial.evidence = evidence
        let unrelated = try await GooseCore.trials(request, trialRecords: [trial])
        #expect(unrelated.delta == nil && unrelated.lower == nil && unrelated.upper == nil)
    }

    @Test func trialAdvanceExplainsFrozenRequirementsWithoutWriting() async throws {
        let now: Int64 = 1_797_944_400
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        func send(_ draft: String, night: String = "2026-12-22") async throws {
            let revision = try await stores.journal.journalRevision()
            let command = TrialCommand(sessionId: "synthetic", generation: 1, dayISO: night, zoneID: "UTC",
                operationId: UUID().uuidString, expectedRevision: Int64(revision),
                trialId: draft.hasPrefix("create:") ? nil : "T-101", protocolId: "Orchid", draftId: draft)
            _ = try await GooseCore.applyTrial(command, strap: stores.strap, journal: stores.journal, nowSec: now)
        }
        func refused(_ phrase: String) async throws {
            let revision = try await stores.journal.journalRevision()
            let records = try await stores.journal.listTrials()
            let history = try await stores.journal.undoable()
            do {
                try await send("advance:T-101")
                Issue.record("An incomplete phase advanced")
            } catch {
                let words = GooseAppModel.reason(error)
                #expect(words.contains(phrase))
                #expect(!words.contains("dose journal"))
            }
            #expect(try await stores.journal.journalRevision() == revision)
            #expect(try await stores.journal.listTrials() == records)
            #expect(try await stores.journal.undoable() == history)
        }
        try await send(#"create:{"compound":"Orchid","hypothesis":"Synthetic","doseMg":200,"baselineDaysRequired":3,"activeDaysRequired":4,"washoutDays":0}"#)
        try await refused("Baseline: 0 of 3")
        // The Android bridge also submits a complete proposed record to this transaction.
        let original = try #require(try await stores.journal.listTrials().first)
        let initialRevision = try await stores.journal.journalRevision()
        var premature = original
        premature.state = .activeStack
        do {
            _ = try await stores.journal.commitTrial(premature, change: .update, expectedRevision: initialRevision, nowSec: now)
            Issue.record("The store accepted an incomplete baseline")
            return
        } catch {
            #expect(try await stores.journal.journalRevision() == initialRevision)
            #expect(try await stores.journal.listTrials() == [original])
        }
        for day in [10, 10, 11] { try await send("observe:60:clean", night: "2026-12-\(day)") }
        try await refused("Baseline: 2 of 3")
        try await send("observe:61:clean", night: "2026-12-12")
        try await send("advance:T-101")
        try await refused("Active: 0 of 4")
        for day in 13...16 { try await send("observe:63:taken", night: "2026-12-\(day)") }
        let revision = try await stores.journal.journalRevision()
        try await send("advance:T-101")
        let washout = try #require(try await stores.journal.listTrials().first)
        #expect(washout.state == .washout)
        #expect(try await stores.journal.journalRevision() == revision + 1)
        try await send("advance:T-101")
        let audit = try #require(try await stores.journal.listTrials().first)
        #expect(audit.state == .verdictAudit)
        #expect(audit.transitions.count == washout.transitions.count + 1)
        #expect(audit.protocolSpec == washout.protocolSpec)
    }

    @Test func trialAutoSyncPairsLateActiveDoseWithoutOverwritingExplicitNoDose() async throws {
        let now: Int64 = 1_797_944_400
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        var trial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-417", hypothesisId: "H-417", hypothesisStatement: "Synthetic fixture",
            competingHypothesis: "Null", compound: "Orchid", doseMg: 200, timingRule: "Daily",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1_796_788_800)
        trial.state = .activeStack
        trial.transitions = [.init(from: .baselineGate, to: .activeStack, timestampSec: 1_797_307_200, note: "Synthetic")]
        trial.activeObservations = [.init(date: "2026-12-15", metricValue: 74, doseTaken: false, confounders: [.travel])]
        try await stores.journal.saveTrial(trial)
        let nights = (16...17).map { day in
            DailyMetric(day: "2026-12-\(day)", totalSleepMin: 415, efficiency: nil, deepMin: nil, remMin: nil,
                        lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: 71, recovery: nil, strain: nil, exerciseCount: nil)
        }
        _ = try await stores.strap.upsertDailyMetrics(nights, deviceId: "my-whoop")
        func sync() async throws -> TrialRecord {
            let revision = try await stores.journal.journalRevision()
            let command = TrialCommand(sessionId: "synthetic", generation: 1, dayISO: "2026-12-17",
                zoneID: "Australia/Perth", operationId: UUID().uuidString, expectedRevision: Int64(revision),
                trialId: "T-417", protocolId: "Orchid", draftId: "autoObserve")
            _ = try await GooseCore.applyTrial(command, strap: stores.strap, journal: stores.journal, nowSec: now)
            return try #require(try await stores.journal.listTrials().first)
        }
        let measured = try await sync()
        #expect(measured.activeObservations.last == DailyTrialObservation(date: "2026-12-16", metricValue: 71))
        for stamp: Int64 in [1_797_307_200, 1_797_393_600] {
            try await stores.journal.logDose(DoseEvent("late-\(stamp)", "orchid", "Orchid", 200, stamp, 5.5,
                                                       utcOffsetSeconds: 28_800))
        }
        let resolved = try await sync()
        #expect(resolved.activeObservations.first == trial.activeObservations.first)
        #expect(resolved.activeObservations.last == DailyTrialObservation(date: "2026-12-16", metricValue: 71, doseTaken: true))
        #expect(resolved.adherencePct == 50)
        let settled = try await stores.journal.journalRevision()
        #expect(try await sync() == resolved)
        #expect(try await stores.journal.journalRevision() == settled)
    }

    @Test func trialAutoSyncKeepsWashoutEvidenceAcrossAnAppend() async throws {
        let now: Int64 = 1_797_944_400
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        var trial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-417", hypothesisId: "H-417", hypothesisStatement: "Synthetic fixture",
            competingHypothesis: "Null", compound: "Orchid", doseMg: 200, timingRule: "Daily",
            primaryMetric: .hrvMs, expectedDirection: .increase, baselineDaysRequired: 3,
            activeDaysRequired: 3, washoutDays: 3, frozenAtEpochSec: 1_796_788_800)
        trial.state = .washout
        trial.transitions = [.init(from: .activeStack, to: .washout, timestampSec: 1_797_307_200, note: "Synthetic washout")]
        trial.washoutObservations = [.init(date: "2026-12-15", metricValue: 74, doseTaken: true),
                                     .init(date: "2026-12-16", metricValue: 80)]
        trial.washoutBreachCount = 1
        try await stores.journal.saveTrial(trial)
        try await stores.journal.logDose(DoseEvent("unknown417", "orchid", "Orchid", 0, 1_797_393_600, 5.5,
                                                   doseUnknown: true, utcOffsetSeconds: 28_800))
        let nights = (16...20).map { day in
            DailyMetric(day: "2026-12-\(day)", totalSleepMin: 415, efficiency: nil, deepMin: nil, remMin: nil,
                        lightMin: nil, disturbances: nil, restingHr: nil, avgHrv: 71, recovery: nil, strain: nil, exerciseCount: nil)
        }
        _ = try await stores.strap.upsertDailyMetrics(nights, deviceId: "my-whoop")
        func send(_ draft: String, night: Int) async throws {
            let revision = try await stores.journal.journalRevision()
            let command = TrialCommand(sessionId: "synthetic", generation: 1, dayISO: "2026-12-\(night)",
                zoneID: "Australia/Perth", operationId: UUID().uuidString, expectedRevision: Int64(revision),
                trialId: "T-417", protocolId: "Orchid", draftId: draft)
            _ = try await GooseCore.applyTrial(command, strap: stores.strap, journal: stores.journal, nowSec: now)
        }
        try await send("autoObserve", night: 18)
        let synced = try #require(try await stores.journal.listTrials().first)
        #expect(Array(synced.washoutObservations.prefix(2)) == trial.washoutObservations)
        #expect(synced.washoutObservations.last == DailyTrialObservation(date: "2026-12-17", metricValue: 71))
        #expect(synced.washoutBreachCount == 1)
        let projection = try await GooseCore.trials(
            TrialsRequest(generation: 1, sessionId: "synthetic", sourceRevision: 0, nowSec: now,
                          dayISO: "2026-12-22", zoneID: "Australia/Perth", trialId: "T-417", findingId: nil),
            strap: stores.strap, journal: stores.journal)
        let page = presentTrials(projection)
        #expect(page.phaseProgress == "Washout: 0 of 3 consecutive days without a dose.")
        #expect(page.recordableDoseDay == "2026-12-17")
        #expect(TrialsHostView.observationNight(for: page) == "2026-12-18")
        let revision = try await stores.journal.journalRevision()
        try await send("autoObserve", night: 18)
        do {
            try await send("advance:T-417", night: 18)
            Issue.record("Auto-sync inferred a clean streak")
        } catch {
            #expect(GooseAppModel.reason(error).contains("Washout: 0 of 3"))
        }
        #expect(try await stores.journal.journalRevision() == revision)
        try await send("observe:71:clean", night: 18)
        let confirmed = try await stores.journal.journalRevision()
        try await send("observe:71:clean", night: 18)
        #expect(try await stores.journal.journalRevision() == confirmed)
        try await stores.journal.logDose(DoseEvent("known417", "orchid", "Orchid", 200, 1_797_566_400, 5.5,
                                                   utcOffsetSeconds: 28_800))
        try await send("autoObserve", night: 20)
        let later = try #require(try await stores.journal.listTrials().first)
        #expect(later.washoutObservations.map(\.doseTaken) == [true, nil, false, true, nil])
        #expect(later.washoutBreachCount == 2)
        #expect(later.consecutiveCleanWashoutDays == 0)
        try await send("end", night: 20)
        let ended = try #require(try await stores.journal.listTrials().first)
        #expect(ended.state == .inconclusive)
        #expect(ended.evidence == nil)
        #expect(ended.washoutObservations == later.washoutObservations)
    }

    @Test func trialCommandsRejectUnknownDraftsAndMalformedReadingsWithoutMutatingState() async throws {
        let nowSec: Int64 = 1_766_400_000
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(nowSec)))
        defer { stores.remove() }

        // Bare/unknown draft without `create:` or valid creation structure fails closed before touching revision.
        await #expect(throws: BehavioursCoreError.self) {
            _ = try await GooseCore.applyTrial(
                TrialCommand(
                    sessionId: "trial-strict",
                    generation: 1,
                    dayISO: "2026-12-22",
                    zoneID: "Australia/Perth",
                    operationId: "bad-create",
                    expectedRevision: 0,
                    trialId: nil,
                    protocolId: "default",
                    draftId: "save"
                ),
                strap: stores.strap,
                journal: stores.journal,
                nowSec: nowSec
            )
        }
        #expect(try await stores.journal.listTrials().isEmpty)

        // Malformed dose number in `create:` is rejected rather than coerced to 0 mg.
        await #expect(throws: BehavioursCoreError.self) {
            _ = try await GooseCore.applyTrial(
                TrialCommand(
                    sessionId: "trial-strict",
                    generation: 1,
                    dayISO: "2026-12-22",
                    zoneID: "Australia/Perth",
                    operationId: "bad-dose",
                    expectedRevision: 0,
                    trialId: nil,
                    protocolId: "Magnesium",
                    draftId: "create:Magnesium|Lifts HRV|notANumber|HRV|Increase"
                ),
                strap: stores.strap,
                journal: stores.journal,
                nowSec: nowSec
            )
        }
        #expect(try await stores.journal.listTrials().isEmpty)

        let created = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-strict",
                generation: 2,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "create",
                expectedRevision: 0,
                trialId: nil,
                protocolId: "Magnesium Glycinate",
                draftId: "create:Magnesium Glycinate|Evening magnesium lifts next-night HRV|400|HRV|Increase"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec
        )
        let revAfterCreate = created.revision
        let initialTrial = try #require(try await stores.journal.listTrials().first)
        #expect(initialTrial.state == .baselineGate && initialTrial.baselineObservations.isEmpty)

        // Unknown draft on an existing trialId NEVER falls back to advancing phase.
        for invalidDraft in ["save", "confirm", "unknown_token", ""] {
            await #expect(throws: BehavioursCoreError.self) {
                _ = try await GooseCore.applyTrial(
                    TrialCommand(
                        sessionId: "trial-strict",
                        generation: 3,
                        dayISO: "2026-12-22",
                        zoneID: "Australia/Perth",
                        operationId: "unknown-op",
                        expectedRevision: revAfterCreate,
                        trialId: created.trialId,
                        protocolId: "Magnesium Glycinate",
                        draftId: invalidDraft
                    ),
                    strap: stores.strap,
                    journal: stores.journal,
                    nowSec: nowSec + 30
                )
            }
        }

        // Malformed observation numbers or flags NEVER coerce to `0.0`.
        for malformedObs in ["observe:abc:taken", "observe::taken", "observe:61.5:bogus"] {
            await #expect(throws: BehavioursCoreError.self) {
                _ = try await GooseCore.applyTrial(
                    TrialCommand(
                        sessionId: "trial-strict",
                        generation: 4,
                        dayISO: "2026-12-22",
                        zoneID: "Australia/Perth",
                        operationId: "bad-obs",
                        expectedRevision: revAfterCreate,
                        trialId: created.trialId,
                        protocolId: "Magnesium Glycinate",
                        draftId: malformedObs
                    ),
                    strap: stores.strap,
                    journal: stores.journal,
                    nowSec: nowSec + 45
                )
            }
        }
        #expect(Int64(try await stores.journal.journalRevision()) == revAfterCreate)
        #expect(try await stores.journal.listTrials() == [initialTrial])

        // Valid observation records exact finite value on paired dose day (`2026-12-21`).
        let obsReceipt = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-strict",
                generation: 5,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "observe.taken",
                expectedRevision: revAfterCreate,
                trialId: created.trialId,
                protocolId: "Magnesium Glycinate",
                draftId: "observe:63.25:taken"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec + 60
        )
        let afterObs = try #require(try await stores.journal.listTrials().first { $0.protocolSpec.trialId == created.trialId })
        #expect(afterObs.baselineObservations.count == 1)
        #expect(afterObs.baselineObservations.first?.date == "2026-12-21")
        #expect(afterObs.baselineObservations.first?.metricValue == 63.25)
        #expect(afterObs.baselineObservations.first?.doseTaken == true)

        // Explicit `create:` ignores any stale selected `trialId` and creates a new trial cleanly.
        let secondReceipt = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-strict",
                generation: 6,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "create",
                expectedRevision: obsReceipt.revision,
                trialId: created.trialId,
                protocolId: "L-Theanine",
                draftId: "create:L-Theanine|Evening L-theanine lifts HRV|200|HRV|Increase"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec + 90
        )
        #expect(secondReceipt.trialId == "T-102")

        // Explicit `end` closes the active trial as inconclusive while keeping its frozen protocol unchanged.
        let activeBeforeEnd = try #require(try await stores.journal.listTrials().first { $0.protocolSpec.trialId == "T-102" })
        let endReceipt = try await GooseCore.applyTrial(
            TrialCommand(
                sessionId: "trial-strict",
                generation: 7,
                dayISO: "2026-12-22",
                zoneID: "Australia/Perth",
                operationId: "end",
                expectedRevision: secondReceipt.revision,
                trialId: "T-102",
                protocolId: "L-Theanine",
                draftId: "end"
            ),
            strap: stores.strap,
            journal: stores.journal,
            nowSec: nowSec + 120
        )
        let endedTrial = try #require(try await stores.journal.listTrials().first { $0.protocolSpec.trialId == "T-102" })
        #expect(endReceipt.revision > secondReceipt.revision)
        #expect(endedTrial.state == .inconclusive)
        #expect(endedTrial.protocolSpec == activeBeforeEnd.protocolSpec)
    }

    @Test func dailyNoteReplacementIsAtomicAndPreservesExistingNoteOnWriteFailure() async throws {
        let nowSec: Int64 = 1_766_400_000
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(nowSec)))
        defer { stores.remove() }
        let dayIso = "2026-12-22"

        let initialWrite = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "note-atomic",
                generation: 1,
                dayISO: dayIso,
                zoneID: "Australia/Perth",
                operationId: "note-1",
                expectedRevision: 0,
                draftId: "Morning HRV steady after sauna",
                canonicalIds: [JournalCatalog.dailyNoteCanonical]
            ),
            strap: stores.strap,
            journal: stores.journal
        )
        #expect(initialWrite.committed == [JournalCatalog.dailyNoteCanonical] && initialWrite.unapplied.isEmpty)
        let seededNote = try #require(
            try await stores.strap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
                .first { JournalCatalog.isDailyNote($0.question) }
        )
        #expect(seededNote.notes == "Morning HRV steady after sauna")

        // Force the replacement write inside `journal` to abort mid-transaction using an isolated fixture-owned
        // DatabaseQueue while WhoopStore is closed (zero parallel writers); the previous note MUST survive intact.
        let strapPath = stores.strap.databasePath
        try stores.strap.close()
        do {
            let triggerDb = try DatabaseQueue(path: strapPath)
            defer { try? triggerDb.close() }
            try await triggerDb.write { db in
                try db.execute(sql: """
                    CREATE TRIGGER fail_daily_note_update
                    BEFORE UPDATE ON journal
                    WHEN OLD.question = 'Daily note'
                    BEGIN
                        SELECT RAISE(ABORT, 'simulated daily note update failure');
                    END;
                    """)
            }
        }

        let failingStrap = try await WhoopStore(path: strapPath)
        let failedReplacement = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "note-atomic",
                generation: 2,
                dayISO: dayIso,
                zoneID: "Australia/Perth",
                operationId: "note-fail",
                expectedRevision: 0,
                draftId: "Replacement that aborts",
                canonicalIds: [JournalCatalog.dailyNoteCanonical]
            ),
            strap: failingStrap,
            journal: stores.journal
        )
        #expect(failedReplacement.committed.isEmpty && failedReplacement.unapplied == [JournalCatalog.dailyNoteCanonical])
        let preservedAfterFailure = try #require(
            try await failingStrap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
                .first { JournalCatalog.isDailyNote($0.question) }
        )
        #expect(preservedAfterFailure.notes == "Morning HRV steady after sauna")
        try failingStrap.close()

        do {
            let cleanupDb = try DatabaseQueue(path: strapPath)
            defer { try? cleanupDb.close() }
            try await cleanupDb.write { db in
                try db.execute(sql: "DROP TRIGGER fail_daily_note_update;")
            }
        }

        let recoveredStrap = try await WhoopStore(path: strapPath)
        defer { try? recoveredStrap.close() }

        // Once the trigger is removed, replacement overwrites in place (never appending onto the prior note).
        let replaced = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "note-atomic",
                generation: 3,
                dayISO: dayIso,
                zoneID: "Australia/Perth",
                operationId: "note-replace",
                expectedRevision: 0,
                draftId: "Evening wind-down settled",
                canonicalIds: [JournalCatalog.dailyNoteCanonical]
            ),
            strap: recoveredStrap,
            journal: stores.journal
        )
        #expect(replaced.committed == [JournalCatalog.dailyNoteCanonical] && replaced.unapplied.isEmpty)
        let afterReplace = try #require(
            try await recoveredStrap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
                .first { JournalCatalog.isDailyNote($0.question) }
        )
        #expect(afterReplace.notes == "Evening wind-down settled")

        // Explicit clear (`""` / `nil`) deletes the daily note row.
        let cleared = try await GooseCore.applyCheckIn(
            CheckInChange(
                sessionId: "note-atomic",
                generation: 4,
                dayISO: dayIso,
                zoneID: "Australia/Perth",
                operationId: "note-clear",
                expectedRevision: 0,
                draftId: "   ",
                canonicalIds: [JournalCatalog.dailyNoteCanonical]
            ),
            strap: recoveredStrap,
            journal: stores.journal,
            changes: [.dayNote(text: nil)]
        )
        #expect(cleared.committed == [JournalCatalog.dailyNoteCanonical] && cleared.unapplied.isEmpty)
        let remainingNotes = try await recoveredStrap.journalEntries(deviceId: JournalRead.nativeSource, from: dayIso, to: dayIso)
            .filter { JournalCatalog.isDailyNote($0.question) }
        #expect(remainingNotes.isEmpty)
    }

    @Test func behavioursRejectBareDoseUuidsAndDetachedStoreCallsFailClosed() async throws {
        let bareUuid = "550e8400-e29b-41d4-a716-446655440000"
        await #expect(throws: BehavioursCoreError.invalidDoseIntake(bareUuid)) {
            _ = try await GooseCore.behaviours(
                BehavioursRequest(
                    generation: 1,
                    sessionId: "dose-strict",
                    sourceRevision: 1,
                    nowSec: 1_766_400_000,
                    dayISO: "2026-12-22",
                    zoneID: "Australia/Perth",
                    union13: true,
                    importedKeys: [],
                    storedKeys: [],
                    nativeKeys: [],
                    numericAnswers: [],
                    doseIds: [bareUuid]
                )
            )
        }

        // Real `doseIntakes` on `BehavioursRequest` preserve 02:15 local biological-day attribution (2026-03-07, NOT 2026-03-08).
        let lateNightEpochSec = Int64(ISO8601DateFormatter().date(from: "2026-03-07T18:15:00Z")!.timeIntervalSince1970)
        let nextDayProj = try await GooseCore.behaviours(
            BehavioursRequest(
                generation: 2,
                sessionId: "dose-strict",
                sourceRevision: 1,
                nowSec: lateNightEpochSec + 43_200,
                dayISO: "2026-03-08",
                zoneID: "Australia/Perth",
                union13: true,
                importedKeys: [],
                storedKeys: [],
                nativeKeys: [],
                numericAnswers: [],
                doseIds: [],
                doseIntakes: [
                    BehaviourDoseDerivation.Intake(
                        id: bareUuid,
                        compoundId: "ethanol",
                        takenAtEpochSec: lateNightEpochSec,
                        amount: 14,
                        unit: .g,
                        utcOffsetSeconds: 8 * 3_600
                    ),
                ]
            )
        )
        #expect(nextDayProj.derivedIds.isEmpty)
        #expect(nextDayProj.orderedIds.contains(JournalRead.normalize("Did you drink any alcohol?")))

        // Detached store-backed `behaviourImpact`, `trials`, and `applyTrial` fail closed instead of returning empty data.
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: 1_766_400_000))
        defer { stores.remove() }

        let impactReq = BehaviourImpactRequest(
            generation: 1,
            sessionId: "detached-check",
            sourceRevision: 0,
            nowSec: 1_766_400_000,
            dayISO: "2026-12-22",
            zoneID: "Australia/Perth",
            questionId: "Did you drink any alcohol?",
            outcome: "HRV",
            lagDays: 0,
            cohortIds: []
        )
        await #expect(throws: BehavioursCoreError.storeUnavailable(.strap)) {
            _ = try await GooseCore.behaviourImpact(impactReq)
        }
        await #expect(throws: BehavioursCoreError.storeUnavailable(.journal)) {
            _ = try await GooseCore.behaviourImpact(impactReq, strap: stores.strap)
        }

        let trialsReq = TrialsRequest(
            generation: 1,
            sessionId: "detached-check",
            sourceRevision: 0,
            nowSec: 1_766_400_000,
            dayISO: "2026-12-22",
            zoneID: "Australia/Perth",
            trialId: nil,
            findingId: nil
        )
        await #expect(throws: BehavioursCoreError.storeUnavailable(.journal)) {
            _ = try await GooseCore.trials(trialsReq)
        }
        await #expect(throws: BehavioursCoreError.storeUnavailable(.strap)) {
            _ = try await GooseCore.trials(trialsReq, journal: stores.journal)
        }

        let trialCmd = TrialCommand(
            sessionId: "detached-check",
            generation: 1,
            dayISO: "2026-12-22",
            zoneID: "Australia/Perth",
            operationId: "create",
            expectedRevision: 0,
            trialId: nil,
            protocolId: "Magnesium",
            draftId: "create:Magnesium|Evening magnesium lifts HRV|400|HRV|Increase"
        )
        await #expect(throws: BehavioursCoreError.storeUnavailable(.journal)) {
            _ = try await GooseCore.applyTrial(trialCmd, strap: stores.strap)
        }
        await #expect(throws: BehavioursCoreError.storeUnavailable(.strap)) {
            _ = try await GooseCore.applyTrial(trialCmd, journal: stores.journal)
        }
    }

    // MARK: - Program Studio and the Vial Bench

    @Test func programStudioStoresWhatWasTypedAndAlignsTitrationToLoggedDoses() async throws {
        let zone = PkZone.utc
        let now: Int64 = 20_000 * 86_400 + 10 * 3_600
        let base = ScheduleInput(id: nil, compoundId: "tirzepatide_sc", dose: .init(text: "2.5", unit: .mg), hour: 8, minute: 0,
                                      recurrence: .weekly)
        var titration = ProgramEditorDraft(kind: .steppedTitration, base: base)
        titration.steps = [.init(dose: .init(unit: .mg), weeks: 4)]
        #expect(titration.problem == .stepAmount(0), "a step with no typed dose is refused, never generated")
        titration.steps = [.init(dose: .init(text: "5", unit: .mg), weeks: 4), .init(dose: .init(text: "7.5", unit: .mg), weeks: 4)]
        let record = try #require(titration.records(replacing: nil, now: now, zone: zone).first)
        #expect(record.steps.map(\.amount) == [2.5, 5, 7.5] && record.steps.map(\.durationDays) == [28, 28, 28])
        #expect(record.stepAdvanceMode == .actualDoseAligned)
        var edit = try #require(ProgramEditorDraft(record, zone: zone))
        #expect(edit.kind == .steppedTitration && edit.removes(from: record) == nil)
        edit.kind = .dailyStack
        #expect(edit.removes(from: record) == "steps 2 to 3")
        #expect(try edit.records(replacing: record, now: now, zone: zone).map(\.steps.count) == [1])

        var cycle = ProgramEditorDraft(kind: .onOffCycle, base: ScheduleInput.new(compoundId: "caffeine", now: now, zone: zone))
        cycle.onDays = 5
        cycle.offDays = 2
        let cycled = try #require(cycle.records(replacing: nil, now: now, zone: zone).first)
        #expect(cycled.cycleOnDays == 5 && cycled.cycleOffDays == 2 && JournalPage.kind(of: cycled) == .onOffCycle)

        let trial = ProgramEditorDraft(kind: .nOf1Trial, base: ScheduleInput.new(compoundId: "magnesium_glycinate", now: now, zone: zone))
        let trialRecord = try #require(trial.records(replacing: nil, now: now, zone: zone).first)
        #expect(trialRecord.steps.map(\.stepKind) == [.washout, .active, .washout] && JournalPage.kind(of: trialRecord) == .nOf1Trial)

        var stack = ProgramEditorDraft(kind: .dailyStack, base: ScheduleInput.new(compoundId: "caffeine", now: now, zone: zone))
        stack.extras = [.init(id: "x", compoundId: "l_theanine", dose: .init(text: "200", unit: .mg))]
        let stackRecords = try stack.records(replacing: nil, now: now, zone: zone)
        #expect(stackRecords.map(\.compoundId) == ["caffeine", "l_theanine"])
        #expect(Set(stackRecords.map { "\($0.startDayIso ?? "") \($0.steps[0].targetLocalMin ?? -1)" }).count == 1, "a stack comes due at one time")
        // Saved again after it failed half way, the stack is the same rows and not more of them.
        stack.extras[0].dose = .init(text: "100", unit: .mg)
        let again = try stack.records(replacing: nil, now: now + 60, zone: zone)
        #expect(Set(again.map(\.id)).count == 2 && again.map(\.id) == stackRecords.map(\.id))

        // Save and cold-reopen the stepped titration program in a scratch store, then verify titration step advancement
        // tracks recorded doses through `PkHorizonEngine.evaluateHorizon` while unlogged dates keep the step pending.
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-prog-studio-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let storePath = dir.appendingPathComponent("biohack.sqlite").path

        var oneWeekTitration = ProgramEditorDraft(
            kind: .steppedTitration,
            base: ScheduleInput(id: nil, compoundId: "tirzepatide_sc", dose: .init(text: "2.5", unit: .mg), hour: 8, minute: 0, recurrence: .weekly)
        )
        oneWeekTitration.firstLength = .init(weeks: 1)
        oneWeekTitration.steps = [.init(dose: .init(text: "5", unit: .mg), weeks: 1), .init(dose: .init(text: "7.5", unit: .mg), weeks: 1)]
        let savedRecord = try #require(oneWeekTitration.records(replacing: nil, now: now, zone: zone).first)
        let bundleDraft = try oneWeekTitration.programDraft(of: [savedRecord], replacing: nil, zoneId: "UTC")

        let writer = try SqliteBiohackStore(path: storePath, zone: zone, clock: { now })
        _ = try await writer.saveProgramBundle(bundleDraft)
        try await writer.close()

        let reopened = try SqliteBiohackStore(path: storePath, zone: zone, clock: { now })
        let persistedSchedules = try await reopened.listSchedules()
        let persistedDosesBefore = try await reopened.listAllDoses()
        try await reopened.close()
        let persisted = try #require(persistedSchedules.first)
        #expect(persisted.id == savedRecord.id && persisted.stepAdvanceMode == .actualDoseAligned)
        #expect(persisted.steps.map(\.doseQuantity.amount) == [2.5, 5, 7.5])
        #expect(persisted.steps.map(\.doseQuantity.unit) == [.mg, .mg, .mg])
        #expect(persistedDosesBefore.isEmpty)

        let tirzSpec = try #require(PkCompoundCatalog.findByIdOrAlias("tirzepatide_sc"))
        let asOfAfterWeek1 = persisted.startEpochSec + 7 * 86_400 + 3_600

        // Negative control: with no logged dose on the scheduled date, the next planned step stays at step 0 (2.5 mg).
        let unloggedHorizon = try PkHorizonEngine.evaluateHorizon(
            compound: tirzSpec,
            confirmedDoses: [],
            schedule: persisted,
            startEpochSec: asOfAfterWeek1 - 3_600,
            endEpochSec: asOfAfterWeek1 + 21 * 86_400,
            asOfEpochSec: asOfAfterWeek1,
            zone: zone
        )
        let unloggedEval = try #require(unloggedHorizon)
        let pendingNext = try #require(unloggedEval.plannedDoses.first)
        #expect(pendingNext.stepIndex == 0 && pendingNext.quantity == DoseQuantity(2.5, .mg))

        // Positive: after recording the week-1 dose, the next planned step advances to step 1 (5 mg).
        let loggedDose = try PkDoseInput(
            id: "tirz-d1",
            compoundId: tirzSpec.id,
            quantity: DoseQuantity(2.5, .mg),
            takenAtEpochSec: persisted.startEpochSec + 60,
            route: .subcutaneous,
            scheduleId: persisted.id
        )
        let loggedHorizon = try PkHorizonEngine.evaluateHorizon(
            compound: tirzSpec,
            confirmedDoses: [loggedDose],
            schedule: persisted,
            startEpochSec: asOfAfterWeek1 - 3_600,
            endEpochSec: asOfAfterWeek1 + 21 * 86_400,
            asOfEpochSec: asOfAfterWeek1,
            zone: zone
        )
        let loggedEval = try #require(loggedHorizon)
        let advancedNext = try #require(loggedEval.plannedDoses.first)
        #expect(advancedNext.stepIndex == 1 && advancedNext.quantity == DoseQuantity(5, .mg))
    }

    /// PROGRAMS-013 and PROGRAMS-009: each step keeps its own unit, a new unit converts every step or clears it, and an edit
    /// leaves what moves the titration on in place.
    @Test func aTitrationKeepsEachStepsUnitAndItsRuleThroughAnEdit() throws {
        let zone = PkZone.utc, now: Int64 = 20_000 * 86_400 + 10 * 3_600
        var program = ProgramEditorDraft(kind: .steppedTitration, base: ScheduleInput(
            id: nil, compoundId: "bpc157_sc", dose: .init(text: "500", unit: .mcg), hour: 8, minute: 0, recurrence: .daily))
        program.steps = [.init(dose: .init(text: "1", unit: .mg), weeks: 1)]
        let record = try #require(program.records(replacing: nil, now: now, zone: zone).first)
        #expect(record.steps.map(\.amount) == [500, 1] && record.steps.map(\.unit) == [.mcg, .mg])
        #expect(ProgramEditorDraft(record, zone: zone)?.steps.first?.dose == DoseAmountEntry(text: "1", unit: .mg))

        program.pickedUnit = .mg
        #expect(program.base.dose == DoseAmountEntry(text: "0.5", unit: .mg) && program.steps[0].dose.quantity == DoseQuantity(1, .mg))
        program.pickedUnit = .iu
        #expect(program.base.amount == nil && program.steps[0].amount == nil)

        var edit = try #require(ScheduleInput(record, zone: zone, allowStepped: true))
        edit.hour = 9
        let edited = try edit.record(replacing: record, now: now, zone: zone) { "unused" }
        #expect(edited.steps.map(\.unit) == [.mcg, .mg] && edited.stepAdvanceMode == .actualDoseAligned)
    }

    /// The route and the form are stored with every dose of a program, so the form shows them and stores the ones it shows.
    @Test func aProgramIsStoredWithTheRouteAndFormThatTheFormShows() throws {
        let zone = PkZone.utc, now: Int64 = 20_000 * 86_400 + 10 * 3_600, resolver = GooseCompoundResolver()
        var form = ProgramEditorDraft(kind: .steppedTitration, base: .new(compoundId: "caffeine", now: now, zone: zone))
        form.steps = [.init(dose: .init(text: "200", unit: .mg), weeks: 1)]
        #expect(form.takenAs(resolver) == ["Caffeine 100 mg · Oral · Immediate Release"])
        var stored = try #require(form.records(replacing: nil, now: now, zone: zone).first)
        #expect(stored.route == .oral && stored.formulation == .immediateRelease)

        // A step with a route of its own keeps it through an edit of the time.
        stored.steps[1].route = .buccal
        var edit = try #require(ProgramEditorDraft(stored, zone: zone))
        edit.base.hour = 9
        #expect(try edit.records(replacing: stored, now: now, zone: zone).first?.steps.map(\.route) == [nil, .buccal])
        // One that the user picks is of every step, and the form stays as it was.
        edit.base.route = .sublingual
        let picked = try #require(edit.records(replacing: stored, now: now, zone: zone).first)
        #expect(picked.route == .sublingual && picked.steps.allSatisfy { $0.route == nil } && picked.formulation == .immediateRelease)
        // Another compound has its own.
        edit.pickCompound("semaglutide_sc", dose: .init(text: "0.25", unit: .mg))
        #expect(edit.takenAs(resolver).first?.contains("Subcutaneous") == true)

        var stack = ProgramEditorDraft(kind: .dailyStack, base: .new(compoundId: "caffeine", now: now, zone: zone))
        stack.extras = [.init(id: "x", compoundId: "l_theanine", dose: .init(text: "200", unit: .mg), route: .sublingual)]
        #expect(try stack.records(replacing: nil, now: now, zone: zone).map(\.route) == [.oral, .sublingual])
        #expect(stack.takenAs(resolver).last?.contains("200 mg · Sublingual") == true)
    }

    /// Every figure of the vial form is the core's answer for the draft (`BiohackStore.vialDraft`, `GooseBiohackTests.VialDraftTests`).
    @Test func vialPreviewFailureRetiresTheOldStrengthAndRefusesLateAnswers() async throws {
        let now: Int64 = 1_766_200_000
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        let vial = VialDraft(compoundId: "semaglutide_sc", amount: 5, unit: .mg, diluentMl: 1,
                             dose: 0.25, doseUnit: .mg, useWithinDays: 28)
        let answer = try await stores.coordinator.vialDraft(vial)
        let revision = try await stores.journal.journalRevision()
        var state = VialBenchPreview()
        let first = state.begin(vial)
        state.receive(answer, revision: revision, request: first)
        #expect(state.ready(for: vial)?.answer.strengthPerMl == 5)
        #expect(state.ready(for: vial)?.answer.draw?.units == 5)
        var changed = vial
        changed.diluentMl = 2
        #expect(state.ready(for: changed) == nil)
        let edited = state.begin(changed)
        state.fail(.unavailable, request: edited)
        state.receive(answer, revision: revision, request: first)
        #expect(state.problem == .unavailable)
        #expect(state.ready(for: vial) == nil && state.ready(for: changed) == nil)
        let retry = state.begin(changed)
        let fresh = try await stores.coordinator.vialDraft(changed)
        state.receive(fresh, revision: revision, request: retry)
        #expect(state.ready(for: changed)?.answer.strengthPerMl == 2.5)
        #expect(state.ready(for: changed)?.answer.draw?.units == 10)
        let lot = try await stores.coordinator.saveVial(changed, expectedRevision: revision)
        let saved = try await stores.journal.journalRevision()
        #expect(saved > revision)
        await #expect(throws: ScheduleEditorError.staleRevision(expected: revision, actual: saved)) {
            try await stores.coordinator.saveVial(changed, expectedRevision: revision)
        }
        let lots = try await stores.journal.listInventoryLots()
        #expect(lots.map(\.id) == [lot.id])
        #expect(lot.unitLabel == "mg" && lot.initialAmount == 5 && lot.diluentMl == 2)
    }

    /// No page works a strength, a draw, the doses left or a name out for itself.
    @Test func theVialFormAsksTheCoreForEveryFigure() async throws {
        let now: Int64 = 1_766_200_000
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        let suite = "goose.tests.vialform.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let model = GooseAppModel(arguments: ["Goose"], defaults: defaults, store: stores.coordinator,
                                  now: { Date(timeIntervalSince1970: Double(now)) }, readHealth: { .notRequested })
        model.refresh()
        await model.settle()

        // 1. Positive: 10 mg vial + 2 mL diluent + 2.5 mg dose -> 5 mg/mL concentration and 0.5 mL (50 U-100 units) draw.
        let validDraft = VialDraft(
            compoundId: "tirzepatide_sc",
            amount: 10,
            unit: .mg,
            diluentMl: 2,
            dose: 2.5,
            doseUnit: .mg,
            useWithinDays: 28
        )
        let answer = try await stores.coordinator.vialDraft(validDraft)
        let revision = try await stores.journal.journalRevision()
        var preview = VialBenchPreview()
        let req = preview.begin(validDraft)
        preview.receive(answer, revision: revision, request: req)
        let checked = try #require(preview.ready(for: validDraft))
        let strength = try #require(checked.answer.strengthPerMl)
        let draw = try #require(checked.answer.draw)
        #expect(strength == 5.0 && draw.milliliters == 0.5 && draw.units == 50)
        #expect(GooseFormatter.strength(strength, unit: checked.answer.unit).text == "5 mg/mL")
        let shown = GooseFormatter.draw(units: draw.units, milliliters: draw.milliliters, vial: checked.answer.name,
                                         strength: strength, strengthUnit: checked.answer.unit)
        #expect(shown.hasDraw && shown.problem == nil)
        #expect(shown.value.text == "50 units")
        #expect(shown.line == "0.5 mL on U-100")
        #expect(shown.sentence == "50 units, 0.5 mL on U-100, from \(checked.answer.name) at 5 mg/mL")

        // Submit the exact preview the editor checked, including its revision.
        let editorView = VialBenchEditor(compoundId: "tirzepatide_sc", context: nil, saved: {})
            .environment(model)
            .environment(\.gooseTheme, model.theme)
        #expect(try render(editorView).width > 0)

        let savedLot = try await checked.save(in: stores.coordinator)
        let mixedLots = try await stores.journal.listInventoryLots()
        #expect(mixedLots == [savedLot])
        #expect(savedLot.label == checked.answer.name && savedLot.compoundId == "tirzepatide_sc")
        #expect(savedLot.vialMg == 10 && savedLot.diluentMl == 2 && savedLot.unitLabel == "mg")
        #expect(savedLot.initialAmount == 10 && savedLot.remainingAmount == 10)
        #expect(savedLot.strength?.perMl == 5 && savedLot.lastDayIso == checked.answer.lastDayIso)
        let mixedPresets = try await stores.journal.listPresets()
        let mixedPreset = try #require(mixedPresets.first { $0.id == savedLot.presetId })

        // Zero and omitted water describe the same new stock. It cannot supply a mixed draw.
        var zeroDiluent = validDraft
        zeroDiluent.diluentMl = 0
        var omittedWater = zeroDiluent
        omittedWater.diluentMl = nil
        let zeroAnswer = try await stores.coordinator.vialDraft(zeroDiluent)
        #expect(try await stores.coordinator.vialDraft(omittedWater) == zeroAnswer)
        let nextRevision = try await stores.journal.journalRevision()
        let zeroReq = preview.begin(zeroDiluent)
        preview.receive(zeroAnswer, revision: nextRevision, request: zeroReq)
        let dry = try #require(preview.answered(for: zeroDiluent))
        #expect(zeroAnswer.missing == [.water])
        #expect(zeroAnswer.strengthPerMl == nil && zeroAnswer.draw == nil)
        #expect(zeroAnswer.mixedDayIso == nil && zeroAnswer.lastDayIso == nil)
        #expect(preview.ready(for: zeroDiluent) == nil)
        #expect(preview.ready(for: validDraft) == nil)
        let dryLot = try await dry.save(in: stores.coordinator)
        let dryRevision = try await stores.journal.journalRevision()
        #expect(dryRevision > nextRevision)
        #expect(dryLot.id != savedLot.id && dryLot.label != savedLot.label)
        let afterDry = try await stores.journal.listInventoryLots()
        #expect(Set(afterDry) == Set([savedLot, dryLot]))
        let presets = try await stores.journal.listPresets()
        #expect(presets.count == 2 && presets.contains(mixedPreset))

        // A new lot cannot take the mixed vial's name. Use the current revision so the name is the refusal.
        var duplicate = zeroDiluent
        duplicate.name = savedLot.label
        let conflict = try await stores.coordinator.vialDraft(duplicate)
        #expect(conflict.nameTakenBy == savedLot.label)
        await #expect(throws: PkInvalidArgument(GooseFormatter.nameTaken(savedLot.label), forTheUser: true)) {
            try await stores.coordinator.saveVial(duplicate, expectedRevision: dryRevision)
        }
        await model.settle()
        try await stores.journal.close()
        try stores.strap.close()
        let reopened = try SqliteBiohackStore(path: stores.directory.appendingPathComponent("biohack.sqlite").path,
                                              zone: .utc, clock: { now })
        let lots = try await reopened.listInventoryLots()
        let storedPresets = try await reopened.listPresets()
        let finalRevision = try await reopened.journalRevision()
        try await reopened.close()
        #expect(finalRevision == dryRevision)
        #expect(storedPresets == presets)
        #expect(lots == afterDry)
        let stock = try #require(lots.first { $0.id == dryLot.id })
        #expect(stock.compoundId == savedLot.compoundId && stock.label == zeroAnswer.name)
        #expect(stock.initialAmount == 10 && stock.remainingAmount == 10 && stock.unitLabel == "mg")
        #expect(stock.vialMg == 10 && stock.diluentMl == nil && stock.strength == nil)
        #expect(stock.reconstitutedAtEpochSec == nil && stock.expiresAtEpochSec == nil && stock.lastDayIso == nil)
        #expect(PendingSyringeDraw(DoseQuantity(2.5, .mg), from: stock) == nil)
        let preset = try #require(storedPresets.first { $0.id == stock.presetId })
        #expect(preset.activeVialId == stock.id && preset.defaultCountOrDose == 2.5 && preset.unit == .mg)
        #expect(preset.diluentMl == nil && preset.concentrationMgPerMl == nil)
    }
}

// MARK: - Wearable sources for trial previews and Auto-sync

@MainActor
struct TrialWearableSourceTests {
    @Test func trialPreviewAndSyncKeepMeasuredWakesUnderSparseComputedDays() async throws {
        let now: Int64 = 1_797_944_400
        let stores = try await DoseEntryTests.Stores(now: Date(timeIntervalSince1970: Double(now)))
        defer { stores.remove() }
        var trial = try Nof1ProtocolEngine.createFrozenTrial(
            trialId: "T-619", hypothesisId: "H-619", hypothesisStatement: "Synthetic fixture",
            competingHypothesis: "Null", compound: "Orchid", doseMg: 200, timingRule: "Daily",
            primaryMetric: .hrvMs, expectedDirection: .increase, frozenAtEpochSec: 1_796_788_800)
        trial.state = .activeStack
        trial.transitions = [.init(from: .baselineGate, to: .activeStack, timestampSec: 1_797_307_200, note: "Synthetic")]
        let explicit = DailyTrialObservation(date: "2026-12-15", metricValue: 74, doseTaken: false, confounders: [.travel])
        trial.activeObservations = [explicit]
        try await stores.journal.saveTrial(trial)
        func metric(_ day: Int, hrv: Double?) -> DailyMetric {
            DailyMetric(day: "2026-12-\(day)", totalSleepMin: hrv == nil ? nil : 420, efficiency: nil,
                        deepMin: nil, remMin: nil, lightMin: nil, disturbances: nil, restingHr: nil,
                        avgHrv: hrv, recovery: nil, strain: hrv == nil ? 4 : nil, exerciseCount: nil)
        }
        _ = try await stores.strap.upsertDailyMetrics([
            metric(16, hrv: 75), metric(19, hrv: 76), metric(20, hrv: 82), metric(21, hrv: 86), metric(22, hrv: 91)
        ], deviceId: "my-whoop")
        _ = try await stores.strap.upsertDailyMetrics((18...22).map { metric($0, hrv: nil) }, deviceId: "my-whoop-noop")
        _ = try await stores.strap.upsertDailyMetrics([metric(17, hrv: 123)], deviceId: "unregistered-other")
        _ = try await stores.strap.upsertJournal([
            JournalEntry(day: "2026-12-18", question: "Travel", answeredYes: true, notes: nil)
        ], deviceId: JournalRead.nativeSource)
        func preview(_ day: Int) async throws -> TrialsProjection {
            try await GooseCore.trials(
                TrialsRequest(generation: 1, sessionId: "synthetic", sourceRevision: 0, nowSec: now,
                              dayISO: "2026-12-\(day)", zoneID: "Australia/Perth", trialId: "T-619", findingId: nil),
                strap: stores.strap, journal: stores.journal)
        }
        let revision = try await stores.journal.journalRevision()
        for day in [17, 18] {
            let blank = try await preview(day)
            #expect(blank.missingReasons.contains("night_observation_unavailable"))
            #expect(blank.recordableDoseDay == nil)
        }
        let measured = try await preview(22)
        #expect(measured.recordableDoseDay == "2026-12-21")
        #expect(measured.observations == [74, 91])
        #expect(try await stores.journal.journalRevision() == revision)
        let command = TrialCommand(sessionId: "synthetic", generation: 1, dayISO: "2026-12-22",
            zoneID: "Australia/Perth", operationId: UUID().uuidString, expectedRevision: Int64(revision),
            trialId: "T-619", protocolId: "Orchid", draftId: "autoObserve")
        _ = try await GooseCore.applyTrial(command, strap: stores.strap, journal: stores.journal, nowSec: now)
        let stored = try #require(try await stores.journal.listTrials().first)
        #expect(stored.activeObservations == [
            explicit,
            DailyTrialObservation(date: "2026-12-18", metricValue: 76, confounders: [.travel]),
            DailyTrialObservation(date: "2026-12-19", metricValue: 82),
            DailyTrialObservation(date: "2026-12-20", metricValue: 86),
            DailyTrialObservation(date: "2026-12-21", metricValue: 91)
        ])
        try stores.strap.close()
        await #expect(throws: (any Error).self) { _ = try await preview(22) }
    }
}
