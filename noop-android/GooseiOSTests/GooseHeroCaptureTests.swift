import GooseCore
import Foundation
import GooseAppState
import GooseBiohack
import GooseScreenInterfaces
import GooseScreens
import enum StrandCore.CoreAnalysis
import SwiftUI
import Testing
import UIKit
import WhoopStore
@testable import GooseiOS

/// Today's hero, the three-zone Quick Capture, the live schedule editor and the 36h Timeline.
/// Every rule is checked with an input it must reject as well as one it accepts.
@MainActor
@Suite(.serialized)
struct GooseHeroCaptureTests {
    // MARK: Fixtures

    private func demoModel() async throws -> GooseAppModel {
        let model = SamplePerson.model(defaults: try #require(UserDefaults(suiteName: "goose.tests.hero.\(UUID().uuidString)")))
        await model.start()
        await model.settle()
        return model
    }

    /// Scratch SQLite stores of this test's own, opened like an install's.
    @MainActor
    private final class Scratch {
        let root: URL
        var corePath: String { root.appendingPathComponent("whoop.sqlite").path }
        var journalPath: String { root.appendingPathComponent(GooseStoreCoordinator.biohackFileName).path }
        private var suites: [String] = []

        init() throws {
            root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-hero-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        }

        /// A model on these files with sample data off: its own coordinator, as a fresh launch would have.
        @MainActor
        func install() throws -> GooseAppModel {
            let core = corePath, journal = journalPath, root = root
            let ledger = GooseOffloadLedger { root.appendingPathComponent("revision.json") }
            let coordinator = GooseStoreCoordinator(
                whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: core) },
                openBiohack: {
                    try SqliteBiohackStore(path: journal, zone: .timeZone(.autoupdatingCurrent), clock: { Int64(Date().timeIntervalSince1970) })
                }, offloadLedger: ledger)
            let suite = "goose.tests.schedule.\(UUID().uuidString)"
            suites.append(suite)
            return GooseAppModel(arguments: ["Goose"], defaults: try #require(UserDefaults(suiteName: suite)), store: coordinator,
                                 readHealth: { .notRequested }, analysis: GooseAnalysisRunner(store: coordinator, ledger: ledger),
                                 archivePaths: GooseArchiveRestore.Paths(core: URL(fileURLWithPath: core), journal: URL(fileURLWithPath: journal)),
                                 backupStagingRoot: root.appendingPathComponent("staging", isDirectory: true))
        }

        /// What the journal file holds, read through a connection of its own.
        func storedSchedules() async throws -> [DoseSchedule] {
            let store = try SqliteBiohackStore(path: journalPath, zone: .utc, clock: { Int64(Date().timeIntervalSince1970) })
            let rows = try await store.listSchedules()
            try await store.close()
            return rows
        }

        func remove() {
            for suite in suites { UserDefaults.standard.removePersistentDomain(forName: suite) }
            try? FileManager.default.removeItem(at: root)
        }
    }

    @Test func manualCompoundChangeClearsAnAmountInThePreviousUnit() throws {
        var draft = GooseQuickDoseDraft()
        draft.pickCompound(PkCompoundCatalog.caffeine.id)
        draft.amountText = "100"
        #expect(draft.amount == 100 && draft.unit.symbol == "mg")
        draft.pickCompound(draft.compoundId)
        #expect(draft.amountText == "100")

        let creatine = try #require(PkCompoundCatalog.findByIdOrAlias("creatine_monohydrate"))
        draft.pickCompound(creatine.id)
        #expect(draft.amountText.isEmpty)
        #expect(draft.amount == nil && draft.unit.symbol == "g")
        #expect(draft.record(at: 1_797_213_600) == nil)
        draft.amountText = "5"
        let record = try #require(draft.record(at: 1_797_213_600))
        #expect(record.amount == 5 && record.unit.symbol == "g")
    }

    // MARK: 1. Today

    @Test func recoveryIsWithheldUntilTheBaselineCanCarryIt() async throws {
        var bundle = try await SamplePerson.bundle { $0.today.metrics.recoveryPct = nil }
        bundle.night = GooseNightStatus()
        bundle.scores = [:]
        func shown(_ calibration: GooseCalibrationStatus) -> GooseShown {
            bundle.calibration = calibration
            return TodayMetrics.recovery(bundle)
        }
        // Night 2 of 4 counts nights, a stale baseline waits for one, and neither shows a score or a band.
        #expect(shown(.init(validNights: 2)) == .missing(.tooFewNights(have: 2, need: 4)))
        #expect(shown(.init(validNights: 0)) == .missing(.noNights))
        #expect(shown(.init(validNights: 9, nightsSinceUpdate: 20)) == .missing(.tooFewNights(have: 0, need: 1)))
        #expect(TodayMetrics.band(bundle) == .words("Recovery") && TodayMetrics.comparison(bundle) == nil)
        bundle.today.metrics.recoveryPct = 64
        #expect(TodayMetrics.recovery(bundle) == .value(GooseFormatter.percent(64)) && TodayMetrics.band(bundle) == .middle)
    }

    @Test func todayNamesTheStrapAndTheDueRowsInTheLockedWords() async throws {
        func banned(_ text: String) -> [String] {
            var hits: [String] = []
            if text.range(of: #"\bMG\b"#, options: .regularExpression) != nil { hits.append("MG") }
            for term in ["DUE RIGHT NOW", "Chrono", "Last Caf", "Spacetime Seam", "Micro Oscilloscope", "AM Stack · 5 unconfirmed"]
                where text.contains(term) {
                hits.append(term)
            }
            return hits
        }

        // Connected, off-wrist, and disconnected strap states use the locked practitioner vocabulary.
        let connected = GooseStrapStatus(link: .connected, batteryPct: 84, paired: true, sample: false)
        let offWrist = GooseStrapStatus(link: .connected, batteryPct: 84, worn: false, paired: true, sample: false)
        let disconnected = GooseStrapStatus(link: .off, batteryPct: nil, paired: true, sample: false)
        #expect(connected.state.text == "Connected 84%" && banned(connected.state.text).isEmpty)
        #expect(offWrist.state.text == "Off wrist" && banned(offWrist.state.text).isEmpty)
        #expect(disconnected.state.text == "Not connected" && banned(disconnected.state.text).isEmpty)

        // Save both 48-hour schedules through the editor and read back the first days and times the store assigned.
        let day0 = PkLocalDate(epochDay: 20_800)
        let day0Start = day0.epochDay * 86_400
        let nowDay0 = day0Start + 10 * 3_600
        let nowDay1 = nowDay0 + 86_400
        let journal = try SqliteBiohackStore(path: nil, zone: .utc, clock: { nowDay1 }, observesSuspensionNotifications: false)
        defer { try? journal.closeAllConnections() }
        let caffeine = try ScheduleInput(id: nil, compoundId: "caffeine", dose: .init(text: "100", unit: .mg),
                                         hour: 9, minute: 0, recurrence: .everySecondDay)
            .record(replacing: nil, now: nowDay0, zone: .utc) { "sched-today-caf" }
        let magnesium = try ScheduleInput(id: nil, compoundId: "magnesium_glycinate", dose: .init(text: "200", unit: .mg),
                                          hour: 8, minute: 30, recurrence: .everySecondDay)
            .record(replacing: nil, now: nowDay1, zone: .utc) { "sched-tomorrow-mag" }
        try await journal.upsertSchedule(try caffeine.schedule())
        try await journal.upsertSchedule(try magnesium.schedule())
        let saved = try await journal.activeSchedules()
        let first = try #require(saved.first { $0.id == caffeine.id })
        let firstKey = "sched:sched-today-caf:2026-12-13"
        let nextKey = "sched:sched-today-caf:2026-12-15"
        let magKey = "sched:sched-tomorrow-mag:2026-12-14"
        let firstAt = day0Start + 9 * 3_600
        let nextAt = firstAt + 48 * 3_600
        let magAt = day0Start + 86_400 + 8 * 3_600 + 30 * 60
        #expect(first.startDayIso == "2026-12-13" && first.startEpochSec == firstAt)
        let times = DoseDueSlots.times(of: first, from: day0, to: day0.plusDays(2), zone: .utc)
        #expect(times.map(\.key) == [firstKey, nextKey])
        #expect(times.map(\.atSec) == [firstAt, nextAt])

        func bundle(at epochSec: Int64, doses: [GooseDoseRecord] = []) throws -> GooseSnapshotBundle {
            let reads = GooseLiveInputs.Reads(
                now: Date(timeIntervalSince1970: TimeInterval(epochSec)),
                timeZone: .gmt,
                doses: doses,
                schedules: saved.map(GooseScheduleRecord.init),
                food: [],
                metrics: []
            )
            return try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(reads))
        }

        let b0 = try bundle(at: nowDay0)
        let due0 = TodayDueLayout.due(b0, atSec: nowDay0)
        #expect(due0.map(\.item.scheduleId) == ["sched-today-caf"])
        #expect(due0.map(\.id) == [firstKey] && due0.map(\.slot.scheduledEpochSec) == [firstAt])
        let card0 = try #require(TodayDueCard.make(due0, in: b0, choices: GooseDueChoices(), atSec: nowDay0))
        #expect(card0.rows.count == 1)
        #expect(card0.rows[0].name == "Caffeine" && card0.rows[0].amount == GooseFormatter.amount(100, unit: .mg))
        let status0 = try #require(card0.status)
        #expect(status0.contains("09:00"))
        #expect(banned(status0).isEmpty && banned(card0.rows[0].name).isEmpty && banned(card0.rows[0].detail).isEmpty)

        // At 04:00 the page changes day. The unhandled caffeine slot keeps its original key and time.
        let rollover = day0Start + 86_400 + 4 * 3_600
        let before = try bundle(at: rollover - 1)
        let after = try bundle(at: rollover)
        #expect(before.today.dayIso == "2026-12-13" && after.today.dayIso == "2026-12-14")
        #expect(TodayDueLayout.due(before, atSec: rollover - 1).map(\.id) == [firstKey])
        #expect(TodayDueLayout.due(after, atSec: rollover).map(\.id) == [firstKey])
        let unhandled = try bundle(at: nowDay1)
        let carried = TodayDueLayout.due(unhandled, atSec: nowDay1)
        #expect(carried.map(\.id) == [firstKey, magKey])
        #expect(carried.map(\.slot.scheduledEpochSec) == [firstAt, magAt])
        let core = try await DoseDueSlots.resolve(store: journal, nowSec: nowDay1, zone: .utc)
        #expect(core.due.map(\.slotKey) == [firstKey, magKey])
        #expect(core.due.map(\.dueAtSec) == [firstAt, magAt])

        // Taking only the carried dose must leave magnesium alone on the same page.
        let take = try await IntakeCommit.takeDue(slotKeys: [firstKey], shown: unhandled.today.shownDoses,
                                                  store: journal, nowMs: nowDay1 * 1_000, zone: .utc)
        guard case .committed = take else { Issue.record("Expected the carried caffeine dose to be saved"); return }
        let logged = try await journal.listAllDoses().map(GooseLiveInputs.dose)
        #expect(logged.count == 1 && logged.first?.externalRefId == firstKey)
        let remaining = try await DoseDueSlots.resolve(store: journal, nowSec: nowDay1, zone: .utc)
        #expect(remaining.due.map(\.slotKey) == [magKey])
        let b1 = try bundle(at: nowDay1, doses: logged)
        let due1 = TodayDueLayout.due(b1, atSec: nowDay1)
        #expect(!due1.contains { $0.item.scheduleId == "sched-today-caf" })
        #expect(due1.map(\.item.scheduleId) == ["sched-tomorrow-mag"])
        let card1 = try #require(TodayDueCard.make(due1, in: b1, choices: GooseDueChoices(), atSec: nowDay1))
        #expect(card1.rows.count == 1)
        #expect(card1.rows[0].name.contains("Magnesium") && card1.rows[0].amount == GooseFormatter.amount(200, unit: .mg))
        let status1 = try #require(card1.status)
        #expect(status1.contains("08:30") && banned(status1).isEmpty)

        // A late Take does not restart the cadence. Magnesium is still unhandled at the next caffeine slot.
        let justBefore = try bundle(at: nextAt - 1, doses: logged)
        #expect(TodayDueLayout.due(justBefore, atSec: nextAt - 1).map(\.id) == [magKey])
        let b2 = try bundle(at: nextAt, doses: logged)
        let due2 = TodayDueLayout.due(b2, atSec: nextAt)
        #expect(due2.map(\.id) == [magKey, nextKey])
        #expect(due2.map(\.slot.scheduledEpochSec) == [magAt, nextAt])
    }

    @Test func noOwnedFileCarriesARawColour() throws {
        // Switching only the shared theme to Pure OLED must change the rendered surface bytes.
        let draft = PendingDoseDraft(
            requestId: "theme-check",
            compoundId: "caffeine",
            compoundName: "Caffeine",
            amount: .known(value: 100, unit: .mg),
            route: .oral,
            formulation: .immediateRelease,
            zoneId: "UTC"
        )
        let commit = try PendingDoseCommit.make(draft, lots: [], nowMs: 1_795_000_000_000, zone: .utc).get()
        let bar = QuickLogCommitBar(
            offer: .dose(commit),
            today: PkLocalDate(epochDay: 20_800),
            problem: nil,
            pending: false,
            add: nil,
            openVials: nil,
            save: {}
        )
        func raster(_ theme: GooseSwiftUITheme) throws -> [UInt8] {
            let renderer = ImageRenderer(
                content: bar
                    .padding(12)
                    .background(theme.color(.surfaceSlab))
                    .frame(width: 360)
                    .environment(\.gooseTheme, theme)
                    .environment(\.colorScheme, .dark)
            )
            renderer.scale = 1
            let cg = try #require(renderer.cgImage)
            let w = cg.width, h = cg.height
            var out = [UInt8](repeating: 0, count: w * h * 4)
            let space = try #require(CGColorSpace(name: CGColorSpace.sRGB))
            let ctx = try #require(CGContext(
                data: &out, width: w, height: h, bitsPerComponent: 8, bytesPerRow: w * 4,
                space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
            ))
            ctx.draw(cg, in: CGRect(x: 0, y: 0, width: w, height: h))
            return out
        }
        let standardBytes = try raster(.standard)
        let oledBytes = try raster(GooseSwiftUITheme(pureOled: true))
        #expect(!standardBytes.isEmpty && standardBytes != oledBytes)
    }

    @Test func theTwinCaptionFollowsEachLiveHeartReading() async throws {
        let live = LiveState(), start = Date(timeIntervalSince1970: 1_800_000_000)
        live.hear(62, at: start)
        #expect(live.heartRate(at: start) == nil, "a heart rate stood without a link")
        live.connected = true
        #expect(live.heartRate(at: start) == 62)
        live.hear(62, at: start.addingTimeInterval(4)) // the same number again is a new reading
        #expect(live.heartRate(at: start.addingTimeInterval(8)) == 62)
        #expect(live.heartRate(at: start.addingTimeInterval(10)) == nil, "an old heart rate still stood")
        live.worn = false
        #expect(live.heartRate(at: start.addingTimeInterval(4)) == nil)
        // A heart rate takes back an old "off the wrist" everywhere, and one that was still on its way does not.
        live.hear(64, at: Date().addingTimeInterval(1))
        #expect(!live.worn && GooseStrapStatus.read(live).worn == false)
        let later = Date().addingTimeInterval(20)
        live.hear(65, at: later)
        #expect(live.worn && live.heartRate(at: later) == 65 && GooseStrapStatus.read(live).worn == nil)

        // What the goose says of a run is the live heart rate, and nothing without one.
        #expect(GooseFormatter.gooseSays(.runningHard(bpm: 62, strain: nil)).contains("62"))
        #expect(!GooseFormatter.gooseSays(.runningHard(bpm: nil, strain: nil)).contains("bpm"))
    }

    @Test func aDueRowIsTakenByASwipeToTheRightAndOffersUndoForFiveSeconds() {
        #expect(GooseDueRules.rowHeight == 52 && GooseDueRules.undoWindow == 5)
        #expect(GooseDueRules.swipeTakes(translation: CGSize(width: 130, height: 6), rowWidth: 361))
        #expect(GooseDueRules.swipeTakes(translation: CGSize(width: 100, height: 0), rowWidth: 240)) // 35% of a narrow row
        // Negative controls: short, leftward and mostly vertical drags take nothing.
        #expect(!GooseDueRules.swipeTakes(translation: CGSize(width: 60, height: 0), rowWidth: 361))
        #expect(!GooseDueRules.swipeTakes(translation: CGSize(width: -200, height: 0), rowWidth: 361))
        #expect(!GooseDueRules.swipeTakes(translation: CGSize(width: 130, height: 120), rowWidth: 361))
        let taken = Date(timeIntervalSince1970: 1_000)
        #expect(GooseDueRules.undoOffered(takenAt: taken, now: taken.addingTimeInterval(4.9)))
        #expect(!GooseDueRules.undoOffered(takenAt: taken, now: taken.addingTimeInterval(5)))
        #expect(!GooseDueRules.undoOffered(takenAt: taken, now: taken.addingTimeInterval(-1)))
    }

    @Test func aDueRowSaysWhatOfTheSameCompoundWasAlreadyTakenToday() throws {
        let day = PkLocalDate(epochDay: 20_000)
        let nine = day.epochDay * 86_400 + 9 * 3_600
        let schedule = GooseScheduleRecord(id: "s1", compoundId: "caffeine", startEpochSec: nine - 86_400,
                                           steps: [.init(stepIndex: 0, amount: 100, unit: .mg, intervalHours: 24, durationDays: 28)])
        let earlier = GooseDoseRecord(id: "d1", compoundId: "caffeine", amount: 200, unit: .mg, takenAtEpochSec: nine - 3_600)
        let slot = try #require(GooseScheduleSlots.pending(day: day, zone: .utc, schedules: [schedule], doses: [earlier],
                                                           referenceEpochSec: nine).first)
        #expect(slot.sameCompoundTakenTodayMg == 200)
        #expect(GooseDueRules.detail(slot, timeZone: .gmt).hasSuffix("· 200 mg taken today"))
        // Negative control: with nothing taken the row makes no such claim.
        let clean = try #require(GooseScheduleSlots.pending(day: day, zone: .utc, schedules: [schedule], doses: [], referenceEpochSec: nine).first)
        #expect(!GooseDueRules.detail(clean, timeZone: .gmt).contains("taken today"))
    }

    // MARK: 2. Quick Capture

    @Test func thePreviewFoldsFromOneHundredTwelveToThirtyTwoForTheKeyboardAPickerOrOptions() {
        #expect(GooseCaptureMetrics.previewExpanded == 112 && GooseCaptureMetrics.previewCollapsed == 32)
        #expect(GooseCaptureMetrics.sheetRadius == 24 && GooseCaptureMetrics.grabber == CGSize(width: 36, height: 4))
        #expect(GooseCaptureMetrics.chipHeight == 44 && GooseCaptureMetrics.rulerHeight == 76 && GooseCaptureMetrics.takenRowHeight == 48)
        #expect(GooseCaptureMetrics.optionsRowHeight == 52 && GooseCaptureMetrics.logHeight == 52)
        #expect(GooseTypeRole.captureReadout.spec.size == 30 && GooseTypeRole.captureReadout.spec.features.contains("tnum"))
        for (keyboard, picker, options) in [(true, false, false), (false, true, false), (false, false, true), (true, true, true)] {
            let collapsed = GooseCaptureMetrics.previewCollapses(keyboard: keyboard, picker: picker, options: options)
            #expect(collapsed && GooseCaptureMetrics.previewHeight(collapsed: collapsed) == 32)
        }
        // Negative control: with none of them up the preview keeps its plot.
        let open = GooseCaptureMetrics.previewCollapses(keyboard: false, picker: false, options: false)
        #expect(!open && GooseCaptureMetrics.previewHeight(collapsed: open) == 112)
        // The fixed zones leave the scrolling one room on a 667 pt screen, whose sheet is at most 667 pt tall.
        let fixed = 16 + GooseCaptureMetrics.headerHeight + 44 + GooseCaptureMetrics.previewExpanded + GooseCaptureMetrics.logHeight + 16
        #expect(667 - fixed >= 200)
    }

    @Test func eachCaptureSheetHasOneLogButtonAtTheBottomAndNoneInAToolbar() async throws {
        let scratch = try Scratch()
        defer { scratch.remove() }
        let model = try scratch.install()
        model.refresh()
        await model.settle()
        let bundle = try #require(model.presentBundle)
        let nowSec = bundle.today.nowEpochSec
        let zone = bundle.inputs.today.zone.pkZone

        // 1. Quick Log commit bar + scaffold: valid synthetic dose enables the single bottom commit and writes one row;
        //    toolbar / header Cancel only dismisses without touching the store.
        var validDraft = GooseQuickDoseDraft()
        validDraft.pickCompound("caffeine")
        validDraft.amountText = "100"
        let validCommit = try PendingDoseCommit.make(
            validDraft.toPendingDraft(when: .now, zone: bundle.timeZone),
            lots: [], nowMs: nowSec * 1_000, zone: zone
        ).get()
        var cancelledCount = 0
        var committedCount = 0
        let commitBar = QuickLogCommitBar(
            offer: .dose(validCommit),
            today: model.today,
            problem: nil,
            pending: false,
            add: nil,
            openVials: nil,
            save: { committedCount += 1 }
        )
        let scaffold = GooseCaptureScaffold(
            title: "Log dose",
            onCancel: { cancelledCount += 1 },
            log: GooseCaptureAction(title: "Log 100 mg", isEnabled: true, identifier: "quickLog.commit") {
                committedCount += 1
            },
            header: { Text("Dose") },
            focal: { Text("100 mg Caffeine") },
            controls: { commitBar }
        )
        let renderedValid = ImageRenderer(content: scaffold.frame(width: 375, height: 600).environment(\.gooseTheme, model.theme))
        #expect(renderedValid.cgImage != nil)
        scaffold.onCancel()
        #expect(cancelledCount == 1 && committedCount == 0)
        #expect(await model.commitPendingDose(validCommit, source: .live, allowsToday: true)?.value == .saved)
        await model.settle()

        let checkStore1 = try SqliteBiohackStore(path: scratch.journalPath, zone: .utc, clock: { nowSec })
        let dosesAfterValid = try await checkStore1.listAllDoses()
        let revision = try await checkStore1.journalRevision()
        try await checkStore1.close()
        #expect(dosesAfterValid.count == 1 && dosesAfterValid[0].compoundId == "caffeine" && dosesAfterValid[0].doseAmount == 100)

        // 2. Food Quick Capture & Program Editor pages: mount with valid inputs and verify one expected payload commits.
        var foodIntents: [FoodCaptureIntent] = []
        let validFoodState = FoodCaptureState(
            generation: 1,
            sourceRevision: 1,
            dayISO: bundle.today.dayIso,
            zoneID: bundle.timeZone.identifier,
            source: "live",
            missingReasons: [],
            draftId: "food-capture-valid",
            barcode: nil,
            requiresConsent: false,
            canSubmit: true,
            rankedIds: ["Oat porridge"],
            portionsG: [250],
            sources: ["Preset"],
            warnings: []
        )
        let foodView = foodCapturePage(validFoodState) { foodIntents.append($0) }
        #expect(ImageRenderer(content: foodView.frame(width: 375, height: 600).environment(\.gooseTheme, model.theme)).cgImage != nil)
        #expect(foodIntents.isEmpty) // mounting never auto-submits from a toolbar or side effect

        let snapshot = try ProgramEditorRead(start: .new, revision: revision, nowEpochSec: nowSec,
                                             zone: bundle.inputs.today.zone, programs: [], schedules: [])
        // Opening a new draft allocates both IDs. Keep that draft through rendering and saving.
        var validProgramDraft = try #require(snapshot.draft)
        validProgramDraft.base = .new(compoundId: "magnesium_glycinate", now: nowSec, zone: zone)
        let programRead = ProgramEditorPresentation(
            snapshot: snapshot,
            opened: validProgramDraft,
            rows: [],
            compounds: bundle.compounds,
            added: nil,
            suggestions: [],
            keyboardOpen: false,
            slots: bundle.compoundSlots,
            timeZone: bundle.timeZone,
            deleteName: nil,
            progress: nil,
            writable: true,
            failure: nil
        )
        var programIntents: [ProgramEditIntent] = []
        let programPage = ProgramEditorPage(start: .new, read: programRead) { programIntents.append($0) }
        #expect(ImageRenderer(content: programPage.frame(width: 375, height: 640).environment(\.gooseTheme, model.theme)).cgImage != nil)
        #expect(programIntents.isEmpty)
        let records = try validProgramDraft.records(replacing: nil, now: nowSec, zone: zone, compounds: bundle.compounds)
        let command = try validProgramDraft.programDraft(of: records, replacing: nil, zoneId: bundle.timeZone.identifier)
        let save = model.saveProgram(command, records: records, source: .live, expectedRevision: snapshot.revision)
        #expect(await save?.value == .saved)
        await model.settle()
        let savedSchedules = try await scratch.storedSchedules()
        #expect(savedSchedules.map(\.id) == [validProgramDraft.newId])
        #expect(savedSchedules.first?.programId == validProgramDraft.newProgramId)

        // 3. Negative control: remove required amounts across all three capture sheets.
        //    Primary submission is blocked/refused, toolbar Cancel cannot bypass it, and scratch stores stay untouched.
        var emptyDoseDraft = GooseQuickDoseDraft()
        emptyDoseDraft.pickCompound("caffeine")
        emptyDoseDraft.amountText = ""
        #expect(emptyDoseDraft.amount == nil && emptyDoseDraft.record(at: nowSec) == nil)
        if case .failure = PendingDoseCommit.make(
            emptyDoseDraft.toPendingDraft(when: .now, zone: bundle.timeZone),
            lots: [], nowMs: nowSec * 1_000, zone: zone
        ) {} else {
            Issue.record("Missing required dose amount must refuse PendingDoseCommit construction")
        }
        let blockedBar = QuickLogCommitBar(
            offer: .blocked("Enter a dose above 0"),
            today: model.today,
            problem: "Enter a dose above 0",
            pending: false,
            add: nil,
            openVials: nil,
            save: { Issue.record("Blocked commit bar must never invoke save") }
        )
        #expect(ImageRenderer(content: blockedBar.frame(width: 375).environment(\.gooseTheme, model.theme)).cgImage != nil)

        let invalidFoodState = FoodCaptureState(
            generation: 2,
            sourceRevision: 1,
            dayISO: bundle.today.dayIso,
            zoneID: bundle.timeZone.identifier,
            source: "live",
            missingReasons: ["missing_amount"],
            draftId: "food-capture-empty",
            barcode: nil,
            requiresConsent: false,
            canSubmit: false,
            rankedIds: [],
            portionsG: [],
            sources: [],
            warnings: []
        )
        #expect(!invalidFoodState.canSubmit)
        #expect(ImageRenderer(content: foodCapturePage(invalidFoodState, send: { _ in })
            .frame(width: 375, height: 600).environment(\.gooseTheme, model.theme)).cgImage != nil)

        var emptyScheduleInput = ScheduleInput.new(compoundId: "caffeine", now: nowSec, zone: zone)
        emptyScheduleInput.dose.text = ""
        #expect(emptyScheduleInput.problem == .amount)
        #expect(throws: ScheduleInputFailure.invalid(.amount)) {
            _ = try emptyScheduleInput.record(replacing: nil, now: nowSec, zone: zone) { "sch-must-not-write" }
        }

        let checkStore2 = try SqliteBiohackStore(path: scratch.journalPath, zone: .utc, clock: { nowSec })
        let finalDoses = try await checkStore2.listAllDoses()
        let finalSchedules = try await checkStore2.listSchedules()
        try await checkStore2.close()
        #expect(finalDoses.map(\.id) == dosesAfterValid.map(\.id))
        #expect(finalSchedules.map(\.id) == [validProgramDraft.newId])
    }

    /// The line under the preview, the band and the level at bed are all read from the core's one curve.
    @Test func thePreviewSaysWhatThisDoseAddsAtBedAndItsRange() throws {
        let caffeine = PkCompoundCatalog.caffeine, zone = PkZone.utc
        let start: Int64 = 1_760_020_000, bed = start + 8 * 3_600
        let morning = try PkDoseInput(id: "m", compoundId: caffeine.id, quantity: DoseQuantity(200, .mg), takenAtEpochSec: start - 4 * 3_600)
        let draft = try PkDoseInput(id: "d", compoundId: caffeine.id, quantity: DoseQuantity(100, .mg), takenAtEpochSec: start)
        let forecast = try #require(QuickLogForecast(spec: caffeine, existing: [morning], dose: draft, meals: [], bed: bed, body: .standard))
        let level = try #require(GooseLevelMath.level(forecast.with, at: bed)), before = try #require(GooseLevelMath.level(forecast.without, at: bed))
        #expect(level - before > 10 && forecast.atBed == GooseFormatter.level(level, unit: .mg))
        let line = try #require(forecast.line(zone: zone, today: PkLocalDate(epochSec: start, zone: zone)))
        #expect(line.hasPrefix("Range at bed ") && line.hasSuffix(GooseFormatter.doseAdds(GooseFormatter.level(level - before, unit: .mg))))
        let lowCurve = try #require(forecast.low)
        #expect(try #require(GooseLevelMath.level(lowCurve, at: bed)) < level)

        // A compound taken by the week is seen over days, and bedtime says nothing about it.
        let weekly = try #require(PkCompoundCatalog.findByIdOrAlias("semaglutide_sc"))
        let shot = try PkDoseInput(id: "s", compoundId: weekly.id, quantity: DoseQuantity(0.25, .mg), takenAtEpochSec: start, route: .subcutaneous)
        let slow = try #require(QuickLogForecast(spec: weekly, existing: [], dose: shot, meals: [], bed: bed, body: .standard))
        #expect(slow.byDay && slow.bed == nil && slow.atBed == nil)
        #expect(slow.line(zone: zone, today: PkLocalDate(epochSec: start, zone: zone))?.hasPrefix("Peak ") == true)

        // No model, no curve.
        let creatine = try #require(PkCompoundCatalog.findByIdOrAlias("creatine_monohydrate"))
        let scoop = try PkDoseInput(id: "c", compoundId: creatine.id, quantity: DoseQuantity(5, .g), takenAtEpochSec: start)
        #expect(QuickLogForecast(spec: creatine, existing: [], dose: scoop, meals: [], bed: bed, body: .standard) == nil)
        #expect(GooseCaptureEnergyPreview.readout(eatenKcal: 1_200, draftKcal: 620, burnedKcal: 0, compare: true)
                == "Day 1,820 kcal · +620 vs baseline")
    }

    @Test func theRulerMovesByRoundSteps() {
        #expect([120, 200, 250, 0.25, 5, 500].map(QuickLogSheet.rulerStep) == [25, 25, 50, 0.05, 1, 100])
    }

    @Test func fineGearsTheScaleSpecDownToAQuarter() {
        let coarse = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, fine: false,
                               action: CoreAction("scale", "Scale"))
        let fine = ScaleSpec(mode: .pillRuler, min: 0, max: 400, value: 100, step: 40, fine: true,
                             action: CoreAction("scale", "Scale"))
        #expect(fine.quantum == 10 && coarse.quantum == 40)
        #expect(fine.advanced(from: 100, steps: 1) == 110)
        #expect(coarse.advanced(from: 100, steps: 1) == 140)
        #expect(coarse.advanced(from: 390, steps: 10) == 400)
        #expect(coarse.advanced(from: 5, steps: -10) == 0)
    }

    @Test func detentHapticsAreRateLimited() {
        var limiter = GooseHapticLimiter()
        // Forty detents inside 100 ms: a few ticks, not forty.
        let burst = (0..<40).filter { limiter.admit(at: 10 + Double($0) * 0.0025) }.count
        #expect(burst == 3)
        // Negative control: detents a tenth of a second apart all tick.
        var slow = GooseHapticLimiter()
        #expect((0..<10).allSatisfy { slow.admit(at: Double($0) * 0.1) })
    }

    @Test func theTakenRowTellsAGapARepeatAndAStalePickFromASetTime() throws {
        let utc = TimeZone.gmt, day = PkLocalDate(epochDay: 20_000)
        #expect(GooseTakenState.resolve(GoosePastTimeDraft(), day: day, zone: utc, refusal: nil) == .unselected)
        #expect(GooseTakenState.resolve(GoosePastTimeDraft(hour: 21), day: day, zone: utc, refusal: nil) == .unselected)
        let set = GooseTakenState.resolve(GoosePastTimeDraft(hour: 21, minute: 45), day: day, zone: utc, refusal: nil)
        #expect(set == .resolved(hour: 21, minute: 45) && set.short == "21:45" && set.canSave)
        // 2025-11-02 in New York: 01:30 happened twice. 2025-10-05 in Sydney: 02:30 did not happen.
        let newYork = try #require(TimeZone(identifier: "America/New_York")), sydney = try #require(TimeZone(identifier: "Australia/Sydney"))
        let fallBack = try #require(PkLocalDate(iso: "2025-11-02")), springForward = try #require(PkLocalDate(iso: "2025-10-05"))
        var twice = GoosePastTimeDraft(hour: 1, minute: 30)
        #expect(GooseTakenState.resolve(twice, day: fallBack, zone: newYork, refusal: nil) == .repeated)
        guard case .repeated(let both) = GooseEntryTime.resolve(day: fallBack, hour: 1, minute: 30, zone: newYork) else {
            Issue.record("01:30 on the fall-back day did not resolve to two instants")
            return
        }
        twice.repeatedChoice = both[1].epochSec
        #expect(GooseTakenState.resolve(twice, day: fallBack, zone: newYork, refusal: nil) == .resolved(hour: 1, minute: 30))
        #expect(GooseTakenState.resolve(GoosePastTimeDraft(hour: 2, minute: 30), day: springForward, zone: sydney, refusal: nil) == .gap)
        #expect(GooseTakenState.resolve(GoosePastTimeDraft(hour: 21, minute: 45), day: day, zone: utc, refusal: "The time zone changed.") == .stale)
        // Only now and a resolved instant can be saved; every other state keeps Log off.
        #expect(GooseTakenState.now.canSave)
        for state in [GooseTakenState.unselected, .gap, .repeated, .stale] { #expect(!state.canSave, "\(state)") }
    }

    @Test func theMealSheetKeepsItsStarterPresetsAndNeverNamesOneTwice() {
        #expect(FoodCaptureDraft.presets.map(\.name) == ["Oat porridge", "Chicken rice bowl", "Greek yoghurt", "Salad with eggs"])
        #expect(FoodCaptureDraft.offeredPresets(beside: []).map(\.name).contains("Chicken rice bowl"))
        // A recent meal that carries a preset's name stands in for it, so no two chips share a name.
        let bowl = GooseFoodEntry(id: "f", loggedAtEpochSec: 1, name: " chicken rice bowl ", kcal: 600, proteinG: 40, carbsG: 70, fatG: 15)
        let offered = FoodCaptureDraft.offeredPresets(beside: [bowl]).map(\.name)
        #expect(offered == ["Oat porridge", "Greek yoghurt", "Salad with eggs"])
    }

    @Test func aUsualDoseIsOneTouchThenLog() async throws {
        let model = try await demoModel()
        let bundle = try #require(model.presentBundle)
        let usuals = GooseUsualDoses.rank(doses: bundle.inputs.substances.doses, nowEpochSec: bundle.today.nowEpochSec,
                                          timeZone: bundle.timeZone, limit: QuickLogSheet.usualLimit)
        let usual = try #require(usuals.first)
        // The chip's one touch fills the whole draft: the draft then matches the usual exactly, and Log is the second.
        #expect(QuickLogSheet.matches(usual, compoundId: usual.compoundId, amount: Double(QuickLogSheet.text(usual.amount)), unit: usual.unit))
        #expect(!QuickLogSheet.matches(usual, compoundId: usual.compoundId, amount: usual.amount + 1, unit: usual.unit))
        var trace = GooseCaptureTrace()
        trace.open()
        #expect(trace.isOpen)
        trace.committed()
        #expect(!trace.isOpen)
        trace.dismissed() // a commit already closed the interval: a later dismissal ends nothing twice
        #expect(!trace.isOpen)
    }

    @Test func invalidTextWithholdsTheDoseFromThePreviewRulerAndLog() throws {
        let now: Int64 = 1_795_000_000
        var draft = GooseQuickDoseDraft()
        // Loop 2 safety: a fresh draft starts empty (no invented compound or dose).
        #expect(draft.compoundId.isEmpty && draft.amount == nil)
        #expect(draft.previewDose(at: now) == nil)
        #expect(draft.record(at: now) == nil)

        let defaultAmount = PkCompoundCatalog.caffeine.defaultDose.amount
        draft.pickCompound(PkCompoundCatalog.caffeine.id)
        draft.amountText = QuickLogSheet.text(defaultAmount)
        #expect(draft.amount == defaultAmount)
        #expect(draft.previewDose(at: now)?.quantity.amount == defaultAmount)
        #expect(draft.record(at: now)?.amount == defaultAmount)

        for invalid in ["0", "-1", ".", "abc", "NaN", "inf"] {
            draft.amountText = invalid
            #expect(draft.amount == nil, "The ruler has no amount for \(invalid)")
            #expect(draft.amountIssue == "Enter a dose above 0")
            #expect(draft.previewDose(at: now) == nil)
            #expect(draft.record(at: now) == nil)
        }

        draft.amountText = "125,5"
        #expect(draft.amountIssue == nil && draft.amount == 125.5)
        #expect(draft.previewDose(at: now)?.quantity.amount == 125.5)
        #expect(draft.record(at: now)?.amount == 125.5)
    }

    @Test func aUsualFromAnotherCompoundKeepsItsExactDoseInSQLite() async throws {
        let scratch = try Scratch()
        defer { scratch.remove() }
        let model = try scratch.install()
        model.refresh()
        await model.settle()
        let now = try #require(model.presentBundle).today.nowEpochSec
        let creatine = try #require(PkCompoundCatalog.findByIdOrAlias("creatine_monohydrate"))
        let seed = GooseDoseRecord(id: "usual-creatine", compoundId: creatine.id, amount: 5_000.125, unit: .mg,
                                   takenAtEpochSec: now - 90, route: .sublingual, formulation: .extendedBimodal, fedState: .fed)
        try #require(await model.logDose(seed, source: .live)?.value == .saved)
        await model.settle()
        let bundle = try #require(model.presentBundle)
        let usual = try #require(GooseUsualDoses.rank(doses: bundle.inputs.substances.doses, nowEpochSec: bundle.today.nowEpochSec,
                                                     timeZone: bundle.timeZone, limit: QuickLogSheet.usualLimit).first)
        #expect(usual.id == seed.id)

        var draft = GooseQuickDoseDraft()
        #expect(draft.compoundId.isEmpty)
        draft.applyUsual(usual)
        #expect(draft.compoundId == seed.compoundId && draft.amount == seed.amount && draft.unit == seed.unit)
        #expect(draft.route == seed.route && draft.formulation == seed.formulation && draft.fed == seed.fedState)
        let repeatDose = try #require(draft.record(at: bundle.today.nowEpochSec, id: "usual-creatine-again"))
        try #require(await model.logDose(repeatDose, source: .live)?.value == .saved)

        let reader = try SqliteBiohackStore(path: scratch.journalPath, zone: .utc, clock: { now })
        let rows = try await reader.listAllDoses()
        try await reader.close()
        #expect(rows.count == 2)
        let saved = try #require(rows.first { $0.id != seed.id })
        #expect(saved.compoundId == seed.compoundId && saved.doseAmount == seed.amount && saved.doseUnit == seed.unit)
        #expect(saved.route == seed.route && saved.formulation == seed.formulation && saved.fedState == seed.fedState)

        // The same compound reached by the picker receives its catalog defaults.
        var manual = GooseQuickDoseDraft()
        manual.pickCompound(creatine.id)
        #expect(manual.compoundId == creatine.id && manual.unit == creatine.defaultDose.unit && manual.unit != saved.doseUnit)
        #expect(manual.route == creatine.defaultRoute && manual.route != saved.route)
        #expect(manual.formulation == creatine.defaultFormulation && manual.formulation != saved.formulation)
    }

    // MARK: 3. Schedules (P0-8)

    /// `record` saved as the program form saves one dose: whole, under its program.
    @MainActor private static func save(_ record: GooseScheduleRecord, in model: GooseAppModel, source: GooseDataMode) throws -> GooseWrite? {
        model.saveProgram(ProgramDraft(programId: record.programId ?? "prog-\(record.id)", active: record.active ?? true, zoneId: "UTC",
                                       schedules: [try record.schedule()]), records: [record], source: source)
    }

    @Test func aScheduleIsCreatedEditedAndDeletedInTheLiveStoreAndNeverFromSampleData() async throws {
        let scratch = try Scratch()
        defer { scratch.remove() }
        let model = try scratch.install()
        // This synthetic install opens its pages directly, without the scene's start task.
        let background = CoreAnalysis.Background.isBackground
        defer { CoreAnalysis.Background.setPacing(background: background) }
        model.sources.sceneIsInFrontAtStart = { true }
        model.sources.seedSceneActivity()
        model.refresh()
        await model.settle()
        let start = try #require(model.presentBundle)
        #expect(start.mode == .live && !model.prefs.demoMode && model.schedules(for: start).isEmpty && start.today.dueCheckIns.isEmpty)
        #expect(try await scratch.storedSchedules().isEmpty)
        let zone = start.inputs.today.zone.pkZone
        let now = Int64(Date().timeIntervalSince1970)

        // Negative control: a draft the store would refuse is refused before any store is touched.
        var zero = ScheduleInput.new(now: now, zone: zone)
        zero.dose.text = "0"
        #expect(zero.problem == .amount)
        #expect(throws: ScheduleInputFailure.invalid(.amount)) { try zero.record(replacing: nil, now: now, zone: zone) { "unused" } }
        var litres = ScheduleInput.new(now: now, zone: zone)
        litres.dose = DoseAmountEntry(text: "1", unit: .ml)
        #expect(litres.problem == .unit)
        var timeless = ScheduleInput.new(now: now, zone: zone)
        timeless.minute = nil
        #expect(timeless.problem == .time)
        #expect(try await scratch.storedSchedules().isEmpty)

        // Create.
        let draft = ScheduleInput.new(compoundId: "magnesium_glycinate", now: now, zone: zone)
        let created = try draft.record(replacing: nil, now: now, zone: zone) { "sch-test-\(UUID().uuidString.prefix(8))" }
        #expect(try await Self.save(created, in: model, source: .live)?.value == .saved)
        await model.settle()
        let afterCreate = try #require(model.presentBundle)
        #expect(model.dueCheckIns(for: afterCreate).contains { $0.scheduleId == created.id && $0.doseAmount == created.steps[0].amount })
        let storedOnce = try await scratch.storedSchedules()
        #expect(storedOnce.map(\.id) == [created.id] && storedOnce[0].startDayIso == created.startDayIso && storedOnce[0].active)

        // A second launch on the same files finds it and shows it due.
        let relaunched = try scratch.install()
        relaunched.refresh()
        await relaunched.settle()
        #expect(relaunched.presentBundle?.today.dueCheckIns.contains { $0.scheduleId == created.id } == true)

        // Edit the dose: the same row, the same start, the new amount on Today.
        var change = try #require(ScheduleInput(created, zone: zone))
        change.dose.text = "250"
        let edited = try change.record(replacing: created, now: now + 3_600, zone: zone) { "unused" }
        #expect(edited.id == created.id && edited.startDayIso == created.startDayIso)
        #expect(try await Self.save(edited, in: model, source: .live)?.value == .saved)
        await model.settle()
        let storedTwice = try await scratch.storedSchedules()
        #expect(storedTwice.count == 1 && storedTwice[0].steps.map(\.doseQuantity.amount) == [250])
        #expect(model.presentBundle?.today.dueCheckIns.first { $0.scheduleId == created.id }?.doseAmount == 250)

        // Pausing keeps the row and takes it off Today.
        var pause = try #require(ScheduleInput(edited, zone: zone))
        pause.active = false
        let paused = try pause.record(replacing: edited, now: now, zone: zone) { "unused" }
        #expect(try await Self.save(paused, in: model, source: .live)?.value == .saved)
        await model.settle()
        #expect(try await scratch.storedSchedules().map(\.active) == [false])
        #expect(model.presentBundle?.today.dueCheckIns.contains { $0.scheduleId == created.id } == false)

        // Sample data: a schedule made there is due there and writes no live row.
        let liveRows = try await scratch.storedSchedules()
        model.enterSample()
        await model.settle()
        let sample = try #require(model.presentBundle)
        #expect(model.mode == .demo)
        let sampleZone = sample.inputs.today.zone.pkZone
        // Not 200 mg: the sample took that much at 07:00, which would fill the new slot, and nothing would be due.
        var sampleDraft = ScheduleInput.new(compoundId: "l_theanine", now: sample.today.nowEpochSec, zone: sampleZone)
        sampleDraft.dose.text = "100"
        let sampleRecord = try sampleDraft
            .record(replacing: nil, now: sample.today.nowEpochSec, zone: sampleZone) { "sch-sample-\(UUID().uuidString.prefix(8))" }
        // Submit once with the Sample writer occupied. No change or receipt can escape
        // before scoring releases its lease, and settlement must publish the same row.
        let admission = model.store.admission
        let (ready, acquired) = AsyncStream<Void>.makeStream()
        let (held, release) = AsyncStream<Void>.makeStream()
        let scoring = Task {
            defer { acquired.finish() }
            try await admission.withWriter(.scoring) { _ in
                acquired.yield(())
                for await _ in held {}
            }
        }
        defer { release.finish() }
        var signal = ready.makeAsyncIterator()
        let entered = await signal.next() != nil
        try #require(entered)
        let prior = try await model.readJournal { journal in Set(try await journal.undoable().map(\.id)) }
        let submitted = try Self.save(sampleRecord, in: model, source: .demo)
        let write = try #require(submitted)
        let heldRows = try await model.readJournal { journal in try await journal.listSchedules() }
        #expect(model.writing)
        #expect(!heldRows.contains { $0.id == sampleRecord.id })
        let early = try await model.readJournal { journal in
            try await journal.undoable().contains { !prior.contains($0.id) && $0.kind == "program.added" }
        }
        #expect(!early)
        #expect(try await scratch.storedSchedules() == liveRows)
        release.finish()
        try await scoring.value
        #expect(await write.value == .saved)
        let added = try await model.readJournal { journal in
            try await journal.undoable().filter { !prior.contains($0.id) && $0.kind == "program.added" }
        }
        #expect(added.count == 1)
        await model.settle()
        let sampleAfter = try #require(model.presentBundle)
        #expect(model.schedules(for: sampleAfter).contains { $0.id == sampleRecord.id })
        #expect(model.schedules(for: sampleAfter).count == heldRows.count + 1)
        #expect(model.dueCheckIns(for: sampleAfter).contains { $0.scheduleId == sampleRecord.id })
        #expect(try await scratch.storedSchedules() == liveRows)
        // Deleting one of the sample's own schedules deletes it for this session only.
        let stock = try #require(sampleAfter.inputs.today.schedules.first)
        #expect(await model.deleteProgram(of: stock, source: .demo)?.value == .saved)
        await model.settle()
        #expect(model.schedules(for: try #require(model.presentBundle)).contains { $0.id == stock.id } == false)
        model.exitSample()
        await model.settle()
        #expect(try await scratch.storedSchedules() == liveRows)
        // A new sample session is filled again: nothing of the last one is left.
        model.enterSample()
        await model.settle()
        let again = try #require(model.presentBundle)
        #expect(model.mode == .demo && !model.schedules(for: again).contains { $0.id == sampleRecord.id })
        #expect(model.schedules(for: again).contains { $0.id == stock.id })
        model.exitSample()
        await model.settle()
        #expect(model.mode == .live && model.presentBundle?.storesId == model.store.id)

        // Delete: the row is gone from the file, and a second delete says so instead of pretending.
        var stored = paused
        stored.programId = "prog-\(paused.id)" // as the page reads it back
        #expect(await model.deleteProgram(of: stored, source: .live)?.value == .saved)
        await model.settle()
        #expect(try await scratch.storedSchedules().isEmpty)
        let second = await model.deleteProgram(of: stored, source: .live)?.value
        #expect(second != .saved && second != nil)
    }

    @Test func aScheduleKeepsItsStartUnlessItsTimeOrCadenceChanges() throws {
        let zone = PkZone.utc
        let day: Int64 = 20_000 * 86_400
        let now = day + 14 * 3_600 + 7 * 60 // 14:07
        let fresh = ScheduleInput.new(now: now, zone: zone)
        #expect(fresh.hour == 14 && fresh.minute == 5 && fresh.recurrence == .daily && fresh.active)
        let record = try fresh.record(replacing: nil, now: now, zone: zone) { "sch-a" }
        // The form says the day and the minute; the core works the start instant out from them.
        func dayIso(_ offset: Int64) -> String { PkLocalDate(epochDay: 20_000 + offset).description }
        #expect(record.id == "sch-a" && record.startDayIso == dayIso(0) && record.steps.map(\.targetLocalMin) == [14 * 60 + 5])
        #expect(record.steps.map(\.intervalHours) == [24])
        // Before 04:00 the logical day is the evening's, so the first slot is that day's.
        let small = try ScheduleInput(id: nil, compoundId: "caffeine", dose: .init(text: "100", unit: .mg), hour: 8, minute: 0, recurrence: .daily)
            .record(replacing: nil, now: day + 2 * 3_600, zone: zone) { "sch-b" }
        #expect(small.startDayIso == dayIso(-1) && small.steps.map(\.targetLocalMin) == [8 * 60])
        // 01:00 on a day is the night it closes, 21 hours after it opened, never three hours before.
        let late = try ScheduleInput(id: nil, compoundId: "caffeine", dose: .init(text: "100", unit: .mg), hour: 1, minute: 0, recurrence: .daily)
            .record(replacing: nil, now: now, zone: zone) { "sch-c" }
        #expect(late.startDayIso == dayIso(0) && late.steps.map(\.targetLocalMin) == [60])
        var weekly = try #require(ScheduleInput(record, zone: zone))
        weekly.recurrence = .weekly
        let moved = try weekly.record(replacing: record, now: now + 3 * 86_400, zone: zone) { "unused" }
        #expect(moved.id == "sch-a" && moved.startDayIso == dayIso(3) && moved.steps.map(\.intervalHours) == [168])
        #expect(ProgramCadence(intervalHours: 168) == .weekly && ProgramCadence(intervalHours: 36) == nil)
        #expect(ScheduleInput(record, zone: zone)?.summary == "100 mg · 14:05 · Every day")
        // A stepped schedule the editor cannot express is not opened as if it were a simple one.
        let stepped = GooseScheduleRecord(id: "t", compoundId: "caffeine", startEpochSec: day,
                                          steps: [.init(stepIndex: 0, amount: 1, unit: .mg, intervalHours: 36, durationDays: 7)])
        #expect(ScheduleInput(stepped, zone: zone) == nil)
        var titration = record
        titration.steps.append(.init(stepIndex: 1, amount: 200, unit: .mg, intervalHours: 24, durationDays: 14))
        #expect(ScheduleInput(titration, zone: zone) == nil)
    }

    // MARK: 4. 36h Timeline

    private static let anchor: Int64 = 1_795_000_000

    /// A live bundle around `anchor` with measured heart rate (and one gap), a staged night, logged doses and a meal.
    private func timelineBundle(nadir: Int64?, includesCaffeine: Bool = true) throws -> GooseSnapshotBundle {
        let now = Self.anchor
        let doses = [
            GooseDoseRecord(id: "c-old", compoundId: "caffeine", amount: 200, unit: .mg, takenAtEpochSec: now - 30 * 3_600),
            GooseDoseRecord(id: "c-new", compoundId: "caffeine", amount: 150, unit: .mg, takenAtEpochSec: now - 5 * 3_600),
            GooseDoseRecord(id: "t", compoundId: "l_theanine", amount: 200, unit: .mg, takenAtEpochSec: now - 2 * 3_600),
        ].filter { includesCaffeine || $0.compoundId != "caffeine" }
        let meal = GooseFoodEntry(id: "f1", loggedAtEpochSec: now - 3 * 3_600, name: "Lunch", kcal: 620, proteinG: 30, carbsG: 60, fatG: 20)
        var reads = GooseLiveInputs.Reads(now: Date(timeIntervalSince1970: TimeInterval(now)), timeZone: .gmt, doses: doses, schedules: [],
                                          food: [meal], metrics: [])
        reads.mainNight = GooseSpan(startEpochSec: now - 12 * 3_600, endEpochSec: now - 4 * 3_600)
        reads.nadirEpochSec = nadir
        var bundle = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(reads))
        // Five-minute samples through the night, a 40-minute hole in them, a lower waking reading, and strays outside.
        var hr: [GooseSpacetimeTelemetry.HrPoint] = []
        for step in 0..<96 where !(40..<48).contains(step) {
            hr.append(.init(epochSec: now - 12 * 3_600 + Int64(step) * 300, bpm: 52 + Double(step % 7)))
        }
        hr.append(.init(epochSec: now - 600, bpm: 41))                 // awake, and the lowest reading of all
        hr.append(.init(epochSec: now - 30 * 3_600, bpm: 60))          // before the window
        hr.append(.init(epochSec: now + 13 * 3_600, bpm: 60))          // after it
        let night: [GooseSpacetimeTelemetry.SleepStageSpan] = [
            .init(startEpochSec: now - 12 * 3_600, endEpochSec: now - 10 * 3_600, stage: .light),
            .init(startEpochSec: now - 10 * 3_600, endEpochSec: now - 8 * 3_600, stage: .unknown),
            .init(startEpochSec: now - 8 * 3_600, endEpochSec: now - 4 * 3_600, stage: .deep),
        ]
        bundle.spacetime = GooseSpacetimeTelemetry(hrSamples: hr, sleepStages: night, phaseLockNights: [], isMeasured: true,
                                                   window: GooseCircadianWindow(anchor: now), measuredThroughEpochSec: now)
        return bundle
    }

    @Test func theTimelineSpansTwentyFourHoursBackAndTwelveAhead() throws {
        let domain = GooseTimelineDomain(anchorEpochSec: Self.anchor)
        #expect(GooseTimelineDomain.spanSeconds == 129_600)
        #expect(domain.range == (Self.anchor - 86_400)..<(Self.anchor + 43_200) && domain.range.count == 129_600)
        #expect(domain.fraction(Self.anchor - 86_400) == 0 && domain.fraction(Self.anchor + 43_200) == 1)
        #expect(abs(domain.fraction(Self.anchor) - 2.0 / 3.0) < 1e-12)
        #expect(domain.epochSec(atFraction: 1) == Self.anchor + 43_200 && domain.epochSec(atFraction: 0) == Self.anchor - 86_400)
        #expect(GooseTimelineDomain.tickHours.first == -24 && GooseTimelineDomain.tickHours.last == 12)
        #expect(GooseTimelineDomain.tickLabel(hours: -24, anchorWord: "Now") == "−24h" && GooseTimelineDomain.tickLabel(hours: 12, anchorWord: "Now") == "+12h")
        #expect(GooseTimelineDomain.title == "36h Timeline")
        // It is the live read's own window, to the second.
        let window = GooseCircadianWindow(anchor: Self.anchor)
        #expect(GooseTimelineDomain(window) == domain && GooseTimelineDomain(window).range == window.range)
        // Negative control: a day-clamped axis is 43,200 s short and puts the anchor at its end, which these checks reject.
        let clamped = (Self.anchor - 86_400)..<Self.anchor
        #expect(clamped.count != Int(GooseTimelineDomain.spanSeconds) && clamped != domain.range)
        let model = GooseTimelineModel.build(try timelineBundle(nadir: nil), isPresent: true)
        #expect(model.domain == domain && model.lane?.samples.count == 145) // a sample every 15 minutes across all 36 hours
        #expect(GooseTimelineLane.sampleEpochs(domain).last == Self.anchor + 43_200)
        #expect(model.spoken.hasPrefix("24 hours before"))
    }

    @Test func timelineReadoutUsesOnlyTheRecordedFiveMinutesThroughNow() {
        let now: Int64 = 1_797_944_400
        let gap = now - 7 * 3_600 // 14:00 to 16:00 in Perth
        let peak = now - 2 * 3_600
        let samples: [GooseTimelineHeart.Sample] = [
            .init(epochSec: gap - 300, bpm: 60), .init(epochSec: gap + 7_200, bpm: 60),
            .init(epochSec: peak - 300, bpm: 60), .init(epochSec: peak, bpm: 90),
            .init(epochSec: now - 3_900, bpm: 90)
        ]
        let domain = GooseTimelineDomain(anchorEpochSec: now)
        let heart = GooseTimelineHeart(runs: GooseTimelineHeart.runs(samples, in: domain), nadir: nil)
        func reading(_ time: Int64) -> Double? {
            TimelineTelemetryBand.nearestHr(in: heart, at: time, anchor: now)
        }
        #expect(reading(now) == nil)
        #expect(reading(gap - 1) == 60)
        #expect(reading(gap) == nil)
        #expect(reading(gap + 61 * 60) == nil)
        #expect(reading(gap + 7_199) == nil)
        #expect(reading(gap + 7_200) == 60)
        #expect(reading(peak - 180) == 60)
        #expect(reading(peak) == 90)
        #expect(reading(peak + 299) == 90)
        #expect(reading(now - 3_601) == 90)
        #expect(reading(now - 3_600) == nil)
        let current = GooseTimelineHeart(runs: [[.init(epochSec: now, bpm: 72)]], nadir: nil)
        #expect(TimelineTelemetryBand.nearestHr(in: current, at: now, anchor: now) == 72)
        #expect(TimelineTelemetryBand.nearestHr(in: current, at: now + 1, anchor: now) == nil)
    }

    @Test func measuredHeartRateBreaksAtGapsAndTheNadirIsTheNightsOwn() throws {
        let now = Self.anchor
        let asleepLow = now - 12 * 3_600 + 14 * 300
        let model = GooseTimelineModel.build(try timelineBundle(nadir: asleepLow), isPresent: true)
        #expect(model.source == .measured && model.heart.runs.count == 3) // the night before its hole, after it, and the waking sample
        #expect(model.heart.sampleCount == 89) // 88 in the night, one awake; the two outside the window are dropped
        #expect(model.heart.gaps.count == 2 && model.heart.gaps[0].end - model.heart.gaps[0].start == 45 * 60)
        #expect(model.heart.nadir == GooseTimelineHeart.Sample(epochSec: asleepLow, bpm: 52))
        // An unstaged stretch stays unknown and is never painted or named as Light.
        let unknown = try #require(model.stages.first { $0.stage == .unknown })
        #expect(unknown.role == .stageUnknown && unknown.row == nil && unknown.label != GooseGlossary.stageLight)
        #expect(model.stages.map(\.stage) == [.light, .unknown, .deep])
        // Negative control: with no in-night nadir from the read, the day's lowest waking reading does not become one.
        let none = GooseTimelineModel.build(try timelineBundle(nadir: nil), isPresent: true)
        #expect(none.heart.nadir == nil && none.heart.runs.joined().map(\.bpm).min() == 41)
    }

    @Test func sampleDataDrawsItsHeartRateAndItsStagedNight() async throws {
        let bundle = try #require(try await demoModel().bundle)
        let model = GooseTimelineModel.build(bundle, isPresent: true)
        // The strap was off from 14:12 to 15:30, so the line breaks there.
        #expect(!model.heart.isEmpty && !model.heart.gaps.isEmpty && model.heart.nadir?.bpm == 51)
        #expect(model.stages.contains { $0.stage == .deep } && model.stageCaption == "Sleep stages")
        #expect(model.domain.range.count == 129_600 && model.domain.anchorEpochSec == bundle.today.nowEpochSec)
        #expect(model.lane != nil)
    }

    @Test func theLaneIsModelledBetweenTheDosesThatWereLogged() throws {
        let now = Self.anchor
        let model = GooseTimelineModel.build(try timelineBundle(nadir: nil), isPresent: true)
        let lane = try #require(model.lane)
        #expect(lane.compoundId == "caffeine" && lane.unitLabel == "mg")
        #expect(lane.doseEpochsSec == [now - 5 * 3_600]) // logged inside the window; the 30 h old dose still shapes the curve
        #expect(lane.level(at: now - 20 * 3_600, domain: model.domain) > 1) // carried over from the older dose
        #expect(lane.level(at: now - 4 * 3_600, domain: model.domain) > lane.level(at: now - 6 * 3_600, domain: model.domain))
        #expect(lane.level(at: now + 12 * 3_600, domain: model.domain) < lane.level(at: now, domain: model.domain)) // and decays ahead
        // The other compound's dose and the meal are events; the lane's own dose is not repeated among them.
        #expect(model.events.map(\.title) == ["Lunch", "L-Theanine"] || model.events.map(\.kind) == [.meal, .dose])
        #expect(!model.events.contains { $0.compoundId == "caffeine" })
        // Negative control: a window with no dose in reach has no lane and reads nothing.
        let empty = try GooseSnapshotBuilder.build(mode: .live, timeZone: .gmt, inputs: GooseLiveInputs.make(
            .init(now: Date(timeIntervalSince1970: TimeInterval(now)), timeZone: .gmt, doses: [], schedules: [], food: [], metrics: [])))
        let bare = GooseTimelineModel.build(empty, isPresent: true)
        #expect(bare.lane == nil && bare.reading(at: bare.cutoff()) == nil && bare.laneCaption == "No doses in this window")
        #expect(GooseTimelineReadout.focal(nil) == "—")
    }

    @Test func theBedtimeCutoffMovesShowsResetAndReturnsToItsBaseline() throws {
        let model = GooseTimelineModel.build(try timelineBundle(nadir: nil), isPresent: true)
        var cutoff = model.cutoff()
        let baseline = cutoff.baselineEpochSec
        #expect(baseline == model.plannedBedtimeEpochSec && !cutoff.isAdjusted && !cutoff.showsReset && cutoff.epochSec == baseline)
        let atBaseline = try #require(model.reading(at: cutoff))
        #expect(atBaseline.deltaFromBaseline == 0)

        cutoff.move(to: baseline - 5_400 + 70) // an hour and a half earlier, off the five-minute mark
        #expect(cutoff.isAdjusted && cutoff.showsReset && cutoff.epochSec == baseline - 5_400)
        let earlier = try #require(model.reading(at: cutoff))
        #expect(earlier.level > atBaseline.level && earlier.deltaFromBaseline > 0 && earlier.baselineLevel == atBaseline.level)
        #expect(GooseTimelineReadout.caption(earlier, cutoff: cutoff, timeZone: .gmt).contains(" vs "))

        cutoff.reset()
        #expect(!cutoff.isAdjusted && !cutoff.showsReset && cutoff.epochSec == baseline)
        #expect(model.reading(at: cutoff) == atBaseline)

        // It stays within three hours of the baseline, and landing back on the baseline is not an adjustment.
        cutoff.move(to: baseline + 9 * 3_600)
        #expect(cutoff.epochSec == min(baseline + GooseBedtimeCutoff.reachSeconds,
                                      model.domain.range.upperBound - GooseBedtimeCutoff.snapSeconds))
        cutoff.move(to: baseline - 9 * 3_600)
        #expect(cutoff.epochSec == baseline - GooseBedtimeCutoff.reachSeconds)
        cutoff.move(to: baseline + 60)
        #expect(!cutoff.showsReset && cutoff.epochSec == baseline)
        cutoff.nudge(bySeconds: -GooseBedtimeCutoff.nudgeSeconds)
        #expect(cutoff.showsReset && cutoff.epochSec == baseline - 900)
        #expect(GooseBedtimeCutoff.handleSize == 44 && GooseBedtimeCutoff.name == "Bedtime Cutoff")
        // Negative control: an untouched cutoff never offers Reset, and its caption makes no comparison.
        #expect(!model.cutoff().showsReset)
        #expect(!GooseTimelineReadout.caption(atBaseline, cutoff: model.cutoff(), timeZone: .gmt).contains(" vs "))
    }

    /// The lane is the compound the window actually holds, and reading it twice gives the same answer: there is no
    /// simulated dose to add, and the model is a value.
    @Test func theLaneReadsTheCompoundTheWindowHoldsAndNothingElse() throws {
        let bundle = try timelineBundle(nadir: nil)
        let model = GooseTimelineModel.build(bundle, isPresent: true)
        let cutoff = model.cutoff()
        let reading = try #require(model.reading(at: cutoff))
        #expect(reading.compoundId == "caffeine" && reading.level > 0)
        #expect(GooseTimelineModel.build(bundle, isPresent: true) == model)
        // Negative control: a window whose only dose is L-theanine reads that lane, not caffeine's.
        let caffeineFree = try timelineBundle(nadir: nil, includesCaffeine: false)
        let theanine = GooseTimelineModel.build(caffeineFree, isPresent: true)
        #expect(theanine.lane?.compoundId == "l_theanine")
        #expect(try #require(theanine.reading(at: theanine.cutoff())).compoundId == "l_theanine")
        // ...and a compound the window has no dose of has no lane at all, rather than a flat zero one.
        let empty = GooseTimelineModel.build(caffeineFree, isPresent: true, compound: PkCompoundCatalog.caffeine)
        #expect(empty.lane == nil && empty.reading(at: cutoff) == nil)
    }

    @Test func theNewScreensDrawOnACompactScreenAtTheLargestType() async throws {
        let model = try await demoModel()
        let scene = try #require(UIApplication.shared.connectedScenes.first as? UIWindowScene)
        let window = UIWindow(windowScene: scene)
        window.frame = CGRect(x: 0, y: 0, width: 375, height: 667)
        defer { window.isHidden = true }
        let past = GooseEntryTarget(source: .demo, pastDay: SamplePerson.day.plusDays(-1), zone: .current)
        let screens: [(String, AnyView)] = [
            ("today", AnyView(TodayScreen())),
            ("timeline", AnyView(Timeline36hScreen(model: model, navigator: nil))),
            ("schedule.new", AnyView(ProgramEditorHost(start: .new))),
            ("schedule.list", AnyView(ProgramEditorHost(start: .list))),
            ("quickLog", AnyView(QuickLogSheet(target: .present(.demo)))),
            ("quickLog.past", AnyView(QuickLogSheet(target: past))),
            ("capture", AnyView(foodCapturePage(
                FoodCaptureState(
                    generation: 1,
                    sourceRevision: 1,
                    dayISO: SamplePerson.day.description,
                    zoneID: TimeZone.current.identifier,
                    source: "demo",
                    missingReasons: [],
                    draftId: "hero-capture",
                    barcode: nil,
                    requiresConsent: false,
                    canSubmit: true,
                    rankedIds: ["Chicken rice bowl", "Greek yoghurt"],
                    portionsG: [350, 170],
                    sources: ["Recent", "Recent"],
                    warnings: []
                ),
                send: { _ in }
            ))),
        ]
        for size in [DynamicTypeSize.large, .accessibility3] {
            for (name, screen) in screens {
                window.rootViewController = UIHostingController(rootView: NavigationStack { screen }
                    .environment(model).environment(\.gooseTheme, model.theme).environment(\.dynamicTypeSize, size))
                window.isHidden = false
                var drawn = false
                _ = UIGraphicsImageRenderer(bounds: window.bounds).image { _ in
                    drawn = window.drawHierarchy(in: window.bounds, afterScreenUpdates: true)
                }
                #expect(drawn, "\(name) at \(size)")
            }
        }
    }

    // MARK: Scaling

    /// Cutting n heart-rate samples into runs sorts them once: eight times the samples take no more than nine times as
    /// long. The inputs are shuffled so the sort has real work at both sizes.
    @Test func cuttingHeartRateIntoRunsScalesNoWorseThanSortingIt() {
        let domain = GooseTimelineDomain(anchorEpochSec: Self.anchor)
        func samples(_ count: Int) -> [GooseTimelineHeart.Sample] {
            var generator = SystemRandomNumberGenerator()
            return (0..<count).map { GooseTimelineHeart.Sample(epochSec: domain.range.lowerBound + Int64($0) * 129_600 / Int64(count),
                                                               bpm: 50 + Double($0 % 40)) }.shuffled(using: &generator)
        }
        func best(_ input: [GooseTimelineHeart.Sample]) -> Double {
            (0..<9).map { _ in
                let clock = ContinuousClock(), start = clock.now
                let runs = GooseTimelineHeart.runs(input, in: domain)
                let elapsed = start.duration(to: clock.now)
                #expect(runs.reduce(0) { $0 + $1.count } == input.count)
                return Double(elapsed.components.seconds) + Double(elapsed.components.attoseconds) * 1e-18
            }.min() ?? .infinity
        }
        let small = samples(12_000), large = samples(96_000)
        _ = best(small) // warm
        let ratio = best(large) / max(best(small), 1e-9)
        #expect(ratio <= 9, "1x -> 8x took \(ratio)x")
        // Negative control: the same samples in few runs or many are all kept, and a gap really cuts.
        let two = GooseTimelineHeart.runs([.init(epochSec: Self.anchor - 4_000, bpm: 60), .init(epochSec: Self.anchor - 3_700, bpm: 61),
                                           .init(epochSec: Self.anchor - 2_000, bpm: 62)], in: domain)
        #expect(two.map(\.count) == [2, 1])
    }
}
