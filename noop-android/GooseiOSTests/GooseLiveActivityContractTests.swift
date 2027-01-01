import Foundation
import GooseAppState
import GooseBiohack
import SwiftUI
import Testing
@testable import GooseiOS

/// The Dose Live Activity's payload (budget, curve, redaction) and its fail-closed lifecycle, all through the
/// ActivityKit-free builder and a recording driver, so it runs on any host. Rendering on a device is the UI tests'.
struct GooseLiveActivityContractTests {
    static let t0: Int64 = 1_765_000_000
    static let androidScheduleId = "sched_caffeine_0001"

    private static func caffeine(_ id: String, at sec: Int64, mg: Double = 200) throws -> PkDoseInput {
        try PkDoseInput(id: id, compoundId: PkCompoundCatalog.caffeine.id, quantity: DoseQuantity(mg, .mg), takenAtEpochSec: sec)
    }

    private static func spec(_ id: String) -> PkCompoundSpec? { PkCompoundCatalog.findByIdOrAlias(id) }

    /// The store's due state for one caffeine schedule with an Android-made id: one takeable dose.
    private static func due() async throws -> DoseDueState {
        let store = try SqliteBiohackStore(path: nil, zone: .utc, clock: { t0 })
        try await store.upsertSchedule(try DoseSchedule(
            id: androidScheduleId, compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: t0 - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365)]))
        let state = try await DoseDueSlots.resolve(store: store, nowSec: t0, zone: .utc)
        #expect(state.takeable?.scheduleId == androidScheduleId)
        return state
    }

    private static func token(_ id: String) -> String { "dose-" + String(repeating: "a", count: 24) }

    private static func payload(_ doses: [PkDoseInput], now: Int64, hide: Bool = true,
                                due: DoseDueState? = nil) -> GooseDoseLiveActivityBuilder.Payload? {
        GooseDoseLiveActivityBuilder.build(doses: doses, spec: spec, nowSec: now, due: due, hideCompoundNames: hide, token: token,
                                           card: { _ in "dose-" + String(repeating: "c", count: 24) })
    }

    private static func json(_ p: GooseDoseLiveActivityBuilder.Payload) throws -> String {
        String(decoding: try JSONEncoder().encode(p.attributes), as: UTF8.self) + String(decoding: try JSONEncoder().encode(p.state), as: UTF8.self)
    }

    // MARK: Budget

    @Test func worstCaseContentStateFitsTheBudget() throws {
        #expect(GooseDoseActivityAttributes.maxContentStateBytes == 1024 && GooseDoseActivityAttributes.curvePoints == 48)
        let far = Date(timeIntervalSince1970: 4_102_444_799.987_654_321) // 2099-12-31T23:59:59.99 UTC, fractional seconds
        let worst = GooseDoseActivityAttributes.ContentState(
            onBoardCurve: Array(repeating: UInt16.max, count: GooseDoseActivityAttributes.curvePoints),
            curveStart: far, curveEnd: far, nextWindowStart: far, nextWindowEnd: far,
            scheduleId: Self.token(Self.androidScheduleId), dayIso: "2099-12-31",
            dueLabel: String(repeating: "é", count: GooseDoseLiveActivityBuilder.maxLabelUTF8Bytes / 2), dueCard: Self.token(Self.androidScheduleId),
            peakCanonical: -123_456_789.123_456_78, unitSymbol: "mL")
        let bytes = try JSONEncoder().encode(worst).count
        #expect(bytes <= GooseDoseActivityAttributes.maxContentStateBytes, "\(bytes) B")
        #expect(worst.isWithinPayloadBudget)

        // The builder sheds the optional fields, then shortens the unit, rather than ever exceeding it.
        var huge = worst
        huge.unitSymbol = String(repeating: "u", count: 2_000)
        let fitted = try #require(GooseDoseLiveActivityBuilder.fitted(huge))
        #expect(fitted.isWithinPayloadBudget && fitted.scheduleId == nil && fitted.dueCard == nil && fitted.nextWindowStart == nil && fitted.unitSymbol.count == 8)
        #expect(fitted.onBoardCurve == worst.onBoardCurve)
    }

    @Test func builtPayloadsFitTheBudget() async throws {
        for hide in [true, false] {
            let due = try await Self.due()
            let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: hide, due: due))
            #expect(try JSONEncoder().encode(p.state).count <= GooseDoseActivityAttributes.maxContentStateBytes)
        }
    }

    /// A dose whose amount the model cannot use neither takes the activity away nor names it.
    @Test func aDoseWithNoUsableAmountIsInNoCurveAndNamesNone() throws {
        let good = try Self.caffeine("d1", at: Self.t0)
        let units = try PkDoseInput(id: "d2", compoundId: PkCompoundCatalog.caffeine.id, quantity: DoseQuantity(5, .iu),
                                    takenAtEpochSec: Self.t0 + 600)
        let both = try #require(Self.payload([good, units], now: Self.t0 + 900, hide: false))
        let alone = try #require(Self.payload([good], now: Self.t0 + 900, hide: false))
        #expect(both.attributes == alone.attributes && both.state.onBoardCurve == alone.state.onBoardCurve)
        #expect(Self.payload([units], now: Self.t0 + 900) == nil)
    }

    /// doses-128: a dose of 0 has no curve, and does not take away the one of the dose before it.
    @Test func aDoseOfNothingLeavesTheCurveOfTheOneBefore() throws {
        let good = try Self.caffeine("d1", at: Self.t0), zero = try Self.caffeine("d2", at: Self.t0 + 600, mg: 0)
        #expect(Self.payload([good, zero], now: Self.t0 + 900) == Self.payload([good], now: Self.t0 + 900))
    }

    /// A weekly compound is followed for three days, and is not cleared then.
    @Test func aCurveThatIsCutDoesNotEndCleared() throws {
        let weekly = try PkDoseInput(id: "w", compoundId: "semaglutide_sc", quantity: DoseQuantity(0.25, .mg), takenAtEpochSec: Self.t0)
        #expect(try #require(Self.payload([weekly], now: Self.t0 + 60)).state.isCut == true)
        #expect(try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60)).state.isCut == nil)
    }

    // MARK: Curve

    @Test func normalisationIsExactAndRefusesAnEmptyCurve() throws {
        let (curve, peak) = try #require(GooseDoseLiveActivityBuilder.normalized([0, 1, 2, 4, -3, .nan, .infinity]))
        #expect(peak == 4)
        #expect(curve == [0, 16_384, 32_768, 65_535, 0, 0, 0]) // 16 383.75 and 32 767.5 round half up
        #expect(GooseDoseLiveActivityBuilder.normalized([]) == nil)
        #expect(GooseDoseLiveActivityBuilder.normalized([0, 0, -1, .nan]) == nil)

        let ramp = GooseDoseLiveActivityBuilder.resample([(0, 0), (470, 47)], from: 0, to: 470)
        #expect(ramp.count == 48 && zip(ramp, 0..<48).allSatisfy { abs($0 - Double($1)) < 1e-9 })
        #expect(GooseDoseLiveActivityBuilder.resample([], from: 0, to: 10) == Array(repeating: 0, count: 48))
    }

    @Test func curveIsFortyEightSamplesFromTheLogToTheTail() throws {
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        let s = p.state
        #expect(s.onBoardCurve.count == 48)
        #expect(s.onBoardCurve.max() == 65_535)
        #expect(s.onBoardCurve.first == 0) // nothing absorbed at the moment of the log
        #expect(s.curveStart == Date(timeIntervalSince1970: TimeInterval(Self.t0)))
        #expect(s.curveEnd > s.curveStart.addingTimeInterval(6 * 3_600) && s.curveEnd <= s.curveStart.addingTimeInterval(72 * 3_600))
        #expect(s.onBoardCurve.last.map { $0 > 0 && $0 < 65_535 / 10 } == true) // the tail, not zero and not the peak

        // Faded, or nothing systemic on board: no payload.
        let end = Int64(s.curveEnd.timeIntervalSince1970)
        #expect(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: end) == nil)
        #expect(Self.payload([], now: Self.t0) == nil)
        #expect(Self.payload([try Self.caffeine("later", at: Self.t0 + 600)], now: Self.t0) == nil)
    }

    @Test func secondDoseRestartsTheCurveAndKeepsTheFirstOnBoard() throws {
        let first = try Self.caffeine("d1", at: Self.t0), second = try Self.caffeine("d2", at: Self.t0 + 2 * 3_600)
        let one = try #require(Self.payload([first], now: Self.t0 + 2 * 3_600 + 60))
        let two = try #require(Self.payload([first, second], now: Self.t0 + 2 * 3_600 + 60))
        let alone = try #require(Self.payload([second], now: Self.t0 + 2 * 3_600 + 60))
        #expect(one.attributes == two.attributes) // same compound, names hidden: one activity, updated
        #expect(two.state.curveStart == Date(timeIntervalSince1970: TimeInterval(Self.t0 + 2 * 3_600)))
        #expect(two.state.onBoardCurve.first.map { $0 > 0 } == true) // the first dose is still on board at the second's log
        #expect(alone.state.onBoardCurve.first == 0)
    }

    // MARK: Privacy

    @Test func hiddenNamesLeaveNoCompoundAmountOrScheduleIdInThePayload() async throws {
        let due = try await Self.due()
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: true, due: due))
        #expect(p.attributes == GooseDoseActivityAttributes(compoundId: "", colorSlot: 0, doseLabel: "Scheduled dose"))
        #expect(p.state.peakCanonical == 0 && p.state.unitSymbol.isEmpty)
        #expect(p.state.scheduleId == Self.token(Self.androidScheduleId) && p.state.dayIso != nil && p.state.nextWindowStart != nil)
        #expect(p.state.dueLabel == nil && p.state.dueCard == nil) // the card shows no dose, so there is no Log
        let text = try Self.json(p).lowercased()
        for leak in ["caffeine", "sched_", Self.androidScheduleId, "\"mg\"", "200 mg", "µg"] {
            #expect(!text.contains(leak.lowercased()), "\(leak)")
        }
    }

    @MainActor
    @Test func shownNamesRevealTheDoseButNeverTheScheduleId() async throws {
        let theanineScheduleId = "sched_theanine_0002"
        let due = try await Self.due()
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: false, due: due))
        #expect(p.attributes.compoundId == PkCompoundCatalog.caffeine.id)
        #expect(p.attributes.doseLabel == "Caffeine · 200 mg")
        #expect(p.state.unitSymbol == "mg" && p.state.peakCanonical > 0 && p.state.peakCanonical < 200)
        #expect(p.state.scheduleId == Self.token(Self.androidScheduleId))
        let next = try #require(due.takeable)
        #expect(p.state.dueLabel == "Caffeine · \(next.quantity.exactText)") // the dose that Log stores, not the last one taken
        let caffeineJson = try Self.json(p)
        #expect(!caffeineJson.contains(Self.androidScheduleId) && !caffeineJson.contains(theanineScheduleId))

        // Compact and expanded presentations expose the selected compound when unlocked, without either internal schedule ID.
        let compactSnap = WidgetContent.Snapshot(
            title: "Dose", value: p.attributes.doseLabel, spoken: p.attributes.doseLabel,
            signal: .signalAmber, containsCompounds: true, approvedIntentIds: ["log"]
        )
        let compactUnlocked = WidgetContent(
            family: .compact, snapshot: compactSnap, rendering: .fullColor,
            locked: false, hideCompounds: false, numeralStyle: .tabular, intentIds: ["log"]
        )
        let expandedUnlocked = WidgetContent(
            family: .medium, snapshot: compactSnap, rendering: .fullColor,
            locked: false, hideCompounds: false, numeralStyle: .tabular, intentIds: ["log"]
        )
        #expect(compactUnlocked.visible?.value == "Caffeine · 200 mg")
        #expect(expandedUnlocked.visible?.value == "Caffeine · 200 mg")

        // Negative control 1: change only the selected entry to L-Theanine and require the visible name to follow it without internal IDs.
        let secondStore = try SqliteBiohackStore(path: nil, zone: .utc, clock: { Self.t0 })
        try await secondStore.upsertSchedule(try DoseSchedule(
            id: theanineScheduleId, compoundId: "l_theanine", startEpochSec: Self.t0 - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24, durationDays: 365)]
        ))
        let theanineDue = try await DoseDueSlots.resolve(store: secondStore, nowSec: Self.t0, zone: .utc)
        let theanineDose = try PkDoseInput(id: "d2", compoundId: "l_theanine", quantity: DoseQuantity(100, .mg), takenAtEpochSec: Self.t0)
        let p2 = try #require(Self.payload([theanineDose], now: Self.t0 + 60, hide: false, due: theanineDue))
        #expect(p2.attributes.doseLabel.contains("100 mg") && p2.attributes.compoundId == "l_theanine")
        let theanineJson = try Self.json(p2)
        #expect(!theanineJson.contains(Self.androidScheduleId) && !theanineJson.contains(theanineScheduleId))
        #expect(!theanineJson.lowercased().contains("caffeine"))

        // Negative control 2: lock/redact and require the visible compound name and action to disappear.
        let lockedPresentation = WidgetContent(
            family: .compact, snapshot: compactSnap, rendering: .fullColor,
            locked: true, hideCompounds: false, numeralStyle: .tabular, intentIds: ["log"]
        )
        #expect(lockedPresentation.visible == nil && lockedPresentation.unavailableLabel == "Private" && lockedPresentation.intentIds.isEmpty)
        let redactedPayload = p2.presented(hidden: true, isStale: false)
        #expect(redactedPayload.attributes.compoundId.isEmpty && redactedPayload.state.dueLabel == nil && redactedPayload.state.dueCard == nil)
        #expect(!(try Self.json(redactedPayload)).lowercased().contains("theanine"))
    }

    // MARK: Lifecycle

    @Test func lifecycleStartsUpdatesFadesAndEndsOnUndo() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        let first = try Self.caffeine("d1", at: Self.t0), second = try Self.caffeine("d2", at: Self.t0 + 7_200)
        let p1 = try #require(Self.payload([first], now: Self.t0 + 60))
        let p2 = try #require(Self.payload([first, second], now: Self.t0 + 7_260))

        await controller.sync(p1, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        await controller.sync(p1, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 120))) // nothing new: no call
        await controller.sync(p2, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 7_260)))
        let end = p2.state.curveEnd
        await controller.sync(nil, now: end) // faded: end, dismissed at curveEnd
        #expect(await controller.current == nil)
        #expect(await driver.calls == [.start(p1.attributes, p1.state), .update(p2.state), .end(end)])

        // Undo while the curve is still running: end and remove now.
        await controller.sync(p1, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        await controller.sync(nil, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 120)))
        #expect(await driver.calls.suffix(2) == [.start(p1.attributes, p1.state), .endAllImmediately])
        await controller.sync(nil, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 180)))
        #expect(await driver.calls.count == 5) // nothing running: no further call
    }

    @Test func revealingNamesRestartsTheActivity() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        let dose = try Self.caffeine("d1", at: Self.t0)
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        let shown = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        await controller.sync(hidden, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        await controller.sync(shown, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        #expect(await driver.calls == [.start(hidden.attributes, hidden.state), .endAllImmediately, .start(shown.attributes, shown.state)])
        #expect(await controller.current == shown)
    }

    @Test func disabledActivitiesFailClosed() async throws {
        let driver = RecordingDriver(enabled: false)
        let controller = GooseLiveActivityController(driver: driver)
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        // The launch's first read clears any leftover once; a later disabled sync makes no call at all (N-f).
        await controller.sync(p, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        #expect(await driver.calls == [.endAllImmediately])
        await controller.sync(p, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 120)))
        #expect(await driver.calls == [.endAllImmediately])
        #expect(await controller.current == nil)

        // A refused request (free Apple ID, no extension) leaves nothing running and is retried on the next change.
        let refusing = RecordingDriver(enabled: true, refuses: true)
        let retrying = GooseLiveActivityController(driver: refusing)
        await retrying.sync(p, now: Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60)))
        #expect(await retrying.current == nil)
        #expect(await refusing.calls == [.start(p.attributes, p.state)])

        // Off this platform's ActivityKit the system driver is never enabled.
        #if !(canImport(ActivityKit) && os(iOS) && !targetEnvironment(macCatalyst))
        #expect(await GooseLiveActivityController.systemDriver().isEnabled() == false)
        #endif
    }

    @Test func aLaunchWithNothingOnBoardClearsALeftoverActivity() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        await controller.sync(nil, now: Date())
        await controller.sync(nil, now: Date())
        #expect(await driver.calls == [.endAllImmediately])
    }

    // MARK: Serialisation (R6-05b-check F1)

    /// ActivityKit as the shipped `ActivityKitLiveActivityDriver` drives it, with a suspension at every call: `start`
    /// requests first and then ends every other activity, or, when refused, ends them all and returns false.
    /// `leftover` seeds an activity an earlier launch left behind.
    actor SimActivityKit: GooseLiveActivityDriver {
        private(set) var live: [(id: Int, attributes: GooseDoseActivityAttributes)] = []
        private(set) var maxLive = 0
        private(set) var starts = 0
        private var nextId = 0
        var refuses = false
        let enabled: Bool

        init(leftover: GooseDoseActivityAttributes? = nil, refuses: Bool = false, enabled: Bool = true) {
            if let leftover { live = [(0, leftover)] }
            self.refuses = refuses
            self.enabled = enabled
        }

        var attributes: [GooseDoseActivityAttributes] { live.map(\.attributes) }

        func set(refuses: Bool) { self.refuses = refuses }

        func isEnabled() async -> Bool {
            await Task.yield()
            return enabled
        }

        func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
            starts += 1
            await Task.yield()
            guard !refuses else {
                await endAllImmediately()
                return false
            }
            nextId += 1
            let id = nextId
            live.append((id, attributes))
            // Only one this process started counts; the earlier launch's is ended right after, as on device.
            maxLive = max(maxLive, live.filter { $0.id != 0 }.count)
            await Task.yield()
            live.removeAll { $0.id != id }
            return true
        }

        func update(_ state: GooseDoseActivityAttributes.ContentState) async { await Task.yield() }

        func end(dismissalDate: Date) async {
            await Task.yield()
            live.removeAll()
        }

        func endAllImmediately() async {
            await Task.yield()
            live.removeAll()
        }
    }

    /// Holds every `start` until `release()`, counting how many are inside it at once.
    actor GatedDriver: GooseLiveActivityDriver {
        private(set) var live: [GooseDoseActivityAttributes] = []
        private(set) var entered = 0
        private(set) var maxInStart = 0
        private var inStart = 0
        private var open = false
        private var held: [CheckedContinuation<Void, Never>] = []

        func release() {
            open = true
            held.forEach { $0.resume() }
            held = []
        }

        func isEnabled() async -> Bool { true }

        func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
            entered += 1
            inStart += 1
            maxInStart = max(maxInStart, inStart)
            if !open { await withCheckedContinuation { held.append($0) } }
            inStart -= 1
            live = [attributes]
            return true
        }

        func update(_ state: GooseDoseActivityAttributes.ContentState) async {}
        func end(dismissalDate: Date) async { live = [] }
        func endAllImmediately() async { live = [] }
    }

    private static let raceNow = Date(timeIntervalSince1970: TimeInterval(t0 + 60))

    @Test func concurrentSyncsNeverLeaveTwoActivities() async throws {
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        var passed = 0
        for _ in 0..<200 {
            let kit = SimActivityKit()
            let controller = GooseLiveActivityController(driver: kit)
            async let a: Void = controller.sync(p, now: Self.raceNow)
            async let b: Void = controller.sync(p, now: Self.raceNow)
            _ = await (a, b)
            if await kit.maxLive <= 1, await kit.live.count == 1 { passed += 1 }
        }
        #expect(passed == 200)
    }

    /// A hide-names toggle racing an earlier refresh that read named: whatever order they land in, one activity, hidden.
    @Test func aHideNamesToggleAlwaysWinsOverAnOlderNamedRead() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        for inverted in [false, true] {
            var passed = 0
            for _ in 0..<200 {
                let kit = SimActivityKit()
                let controller = GooseLiveActivityController(driver: kit)
                await controller.sync(named, now: Self.raceNow, generation: 1)
                if inverted {
                    // The hide publish (generation 3) lands first; the older named refresh (generation 2) arrives late.
                    async let h: Void = controller.sync(hidden, now: Self.raceNow, generation: 3)
                    async let n: Void = { await Task.yield(); await controller.sync(named, now: Self.raceNow, generation: 2) }()
                    _ = await (h, n)
                } else {
                    async let n: Void = controller.sync(named, now: Self.raceNow, generation: 2)
                    async let h: Void = { await Task.yield(); await controller.sync(hidden, now: Self.raceNow, generation: 3) }()
                    _ = await (n, h)
                }
                let live = await kit.attributes
                if await kit.maxLive <= 1, live == [hidden.attributes], await controller.current == hidden { passed += 1 }
            }
            #expect(passed == 200, "inverted: \(inverted)")
        }
    }

    @Test func anOlderGenerationIsDroppedEvenAlone() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        await controller.sync(nil, now: Self.raceNow, generation: 5)
        await controller.sync(p, now: Self.raceNow, generation: 4)
        await controller.sync(p, now: Self.raceNow, generation: 5)
        #expect(await driver.calls == [.endAllImmediately])
        #expect(await controller.current == nil)
    }

    // MARK: N-b, N-c

    @Test func anUnreadableStoreLeavesTheRunningActivityAlone() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        await controller.sync(p, now: Self.raceNow)
        await controller.sync(.unavailable, now: Self.raceNow.addingTimeInterval(60))
        #expect(await driver.calls == [.start(p.attributes, p.state)])
        #expect(await controller.current == p)
        // A launch whose store cannot be read does not clear a leftover either; the next readable sync decides.
        let fresh = RecordingDriver(enabled: true)
        let relaunched = GooseLiveActivityController(driver: fresh)
        await relaunched.sync(.unavailable, now: Self.raceNow)
        #expect(await fresh.calls.isEmpty)
        // R6-05b-check-R2 F3: and the unreadable sync did not use up the launch's reconciliation.
        await relaunched.sync(nil, now: Self.raceNow.addingTimeInterval(60))
        #expect(await fresh.calls == [.endAllImmediately])
    }

    // MARK: F2: a refused start never leaves an earlier activity

    @Test func refusedHiddenStartClearsAnEarlierLaunchsNamedActivity() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        let kit = SimActivityKit(leftover: named.attributes, refuses: true)
        let controller = GooseLiveActivityController(driver: kit) // a new launch: current is nil
        await controller.sync(hidden, now: Self.raceNow)
        #expect(await kit.attributes.isEmpty)
        #expect(await controller.current == nil)

        // Granted, the leftover goes as soon as the new one exists: never none-then-two, never the named one left.
        let granted = SimActivityKit(leftover: named.attributes)
        let relaunched = GooseLiveActivityController(driver: granted)
        await relaunched.sync(hidden, now: Self.raceNow)
        #expect(await granted.attributes == [hidden.attributes])
    }

    /// R6-05b-check-R3 N-f: Live Activities off, a fresh launch, and a named activity an earlier launch left: the first
    /// read clears it even though nothing may start, and later disabled syncs leave the empty kit alone.
    @Test func disabledLaunchWithLeftoverNamedActivityClearsIt() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        let kit = SimActivityKit(leftover: named.attributes, enabled: false)
        let controller = GooseLiveActivityController(driver: kit) // a new launch: current is nil
        #expect(await kit.attributes == [named.attributes])
        await controller.sync(hidden, now: Self.raceNow)
        #expect(await kit.attributes.isEmpty)
        #expect(await controller.current == nil)
        await controller.sync(hidden, now: Self.raceNow.addingTimeInterval(60))
        #expect(await kit.attributes.isEmpty)
        #expect(await kit.starts == 0)
    }

    /// R6-05c-check N-5: the launch's first read is superseded while `isEnabled()` is suspended, before it acted, so it
    /// must not use up the reconciliation; the `nil` read that superseded it still clears an earlier launch's activity.
    @Test func supersededFirstReadOnEnabledDriverStillReconciles() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        for _ in 0..<20 {
            let kit = PausingKit(leftover: named.attributes)
            let controller = GooseLiveActivityController(driver: kit) // a new launch: current is nil
            let first = Task { await controller.sync(hidden, now: Self.raceNow, generation: 1) }
            while await kit.enabledCalls < 1 { await Task.yield() }
            let second = Task { await controller.sync(nil, now: Self.raceNow, generation: 2) }
            for _ in 0..<200 { await Task.yield() }
            await kit.release()
            _ = await (first.value, second.value)
            #expect(await kit.starts == 0)
            #expect(await kit.endAlls == 1)
            #expect(await kit.live.isEmpty)
            #expect(await controller.current == nil)
        }
    }

    /// Enabled, with an earlier launch's activity; `isEnabled()` waits for `release()`.
    actor PausingKit: GooseLiveActivityDriver {
        private(set) var live: [GooseDoseActivityAttributes]
        private(set) var enabledCalls = 0
        private(set) var starts = 0
        private(set) var endAlls = 0
        private var open = false
        private var held: [CheckedContinuation<Void, Never>] = []

        init(leftover: GooseDoseActivityAttributes) { live = [leftover] }

        func release() {
            open = true
            held.forEach { $0.resume() }
            held = []
        }

        func isEnabled() async -> Bool {
            enabledCalls += 1
            if !open { await withCheckedContinuation { held.append($0) } }
            return true
        }

        func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
            starts += 1
            live = [attributes]
            return true
        }

        func update(_ state: GooseDoseActivityAttributes.ContentState) async {}
        func end(dismissalDate: Date) async { live = [] }
        func endAllImmediately() async {
            endAlls += 1
            live = []
        }
    }

    @Test func refusedHiddenStartInProcessLeavesNothingNamed() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        let kit = SimActivityKit()
        let controller = GooseLiveActivityController(driver: kit)
        await controller.sync(named, now: Self.raceNow)
        #expect(await kit.attributes == [named.attributes])
        await kit.set(refuses: true)
        await controller.sync(hidden, now: Self.raceNow)
        #expect(await kit.attributes.isEmpty)
        #expect(await controller.current == nil)
    }

    // MARK: N-d: a request landing while another is inside `start` waits for it

    @Test func aRequestLandingDuringStartWaitsForIt() async throws {
        let dose = try Self.caffeine("d1", at: Self.t0)
        let named = try #require(Self.payload([dose], now: Self.t0 + 60, hide: false))
        let hidden = try #require(Self.payload([dose], now: Self.t0 + 60, hide: true))
        for _ in 0..<20 {
            let driver = GatedDriver()
            let controller = GooseLiveActivityController(driver: driver)
            let first = Task { await controller.sync(named, now: Self.raceNow, generation: 1) }
            while await driver.entered < 1 { await Task.yield() }
            let second = Task { await controller.sync(hidden, now: Self.raceNow, generation: 2) }
            // Give the second request every chance to reach `start` too, were the drain not serial.
            for _ in 0..<200 {
                if await driver.entered >= 2 { break }
                await Task.yield()
            }
            await driver.release()
            _ = await (first.value, second.value)
            #expect(await driver.maxInStart == 1)
            #expect(await driver.live == [hidden.attributes])
            #expect(await controller.current == hidden)
        }
    }

    @Test func endingBeforeTheCurveEndsWhileRefusingStillClearsAndRetriesLater() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver)
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        await controller.sync(p, now: Self.raceNow)
        await driver.set(enabled: false, refuses: true) // the owner turned Live Activities off meanwhile
        await controller.sync(nil, now: Self.raceNow.addingTimeInterval(60)) // undone well before curveEnd
        #expect(await controller.current == nil)
        #expect(await driver.calls.last == .endAllImmediately)
        await controller.sync(p, now: Self.raceNow.addingTimeInterval(120)) // disabled: nothing starts
        #expect(await controller.current == nil)
        #expect(await driver.calls.count == 2)
        await driver.set(enabled: true, refuses: false)
        await controller.sync(p, now: Self.raceNow.addingTimeInterval(180)) // enabled again: the next sync starts it
        #expect(await controller.current == p)
        #expect(await driver.calls == [.start(p.attributes, p.state), .endAllImmediately, .start(p.attributes, p.state)])
    }

    @Test func aRefusedStartIsRetriedOnTheNextSync() async throws {
        let driver = RecordingDriver(enabled: true, refuses: true)
        let controller = GooseLiveActivityController(driver: driver)
        let p = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60))
        await controller.sync(p, now: Self.raceNow)
        #expect(await controller.current == nil)
        await driver.set(enabled: true, refuses: false)
        await controller.sync(p, now: Self.raceNow.addingTimeInterval(60))
        #expect(await controller.current == p)
        #expect(await driver.calls == [.start(p.attributes, p.state), .start(p.attributes, p.state)])
    }

    // MARK: n-3

    @Test func doseLabelIsCappedForTheAttributes() {
        let long = String(repeating: "Very long custom compound ", count: 20)
        let label = GooseDoseLiveActivityBuilder.label(long, DoseQuantity(200, .mg))
        #expect(label.count <= GooseDoseLiveActivityBuilder.maxLabelCharacters)
        #expect(label.hasSuffix(" · 200 mg") && label.contains("…"))
        #expect(label.utf8.count <= GooseDoseLiveActivityBuilder.maxLabelUTF8Bytes)
        #expect(GooseDoseLiveActivityBuilder.label("Caffeine", DoseQuantity(200, .mg)) == "Caffeine · 200 mg")
    }

    /// R6-05b-check-R2 N-e: 64 graphemes of "e" + 200 combining acute accents are 64 characters but ~25 KB.
    @Test func doseLabelIsCappedByUTF8BytesForCombiningClusters() throws {
        let heavy = "e" + String(repeating: "\u{0301}", count: 200)
        let name = String(repeating: heavy, count: 64)
        #expect(name.count == 64 && name.utf8.count > 25_000)
        let label = GooseDoseLiveActivityBuilder.label(name, DoseQuantity(200, .mg))
        #expect(label.utf8.count <= GooseDoseLiveActivityBuilder.maxLabelUTF8Bytes)
        #expect(label == "… · 200 mg") // one cluster is 401 bytes: dropped whole, never split
        let attributes = GooseDoseActivityAttributes(compoundId: "custom", colorSlot: 3, doseLabel: label)
        let json = try JSONEncoder().encode(attributes)
        #expect(json.count <= 512)
        #expect(String(data: json, encoding: .utf8) != nil)
        #expect(try JSONDecoder().decode(GooseDoseActivityAttributes.self, from: json) == attributes)

        // A mixed name keeps whole clusters only: every kept grapheme is one of the name's own.
        let mixed = GooseDoseLiveActivityBuilder.label("Ab" + heavy + "cd", DoseQuantity(5, .mg))
        #expect(mixed == "Ab… · 5 mg")
        let family = String(repeating: "👨‍👩‍👧‍👦", count: 40)
        let emoji = GooseDoseLiveActivityBuilder.label(family, DoseQuantity(1, .g))
        #expect(emoji.utf8.count <= GooseDoseLiveActivityBuilder.maxLabelUTF8Bytes && emoji.hasSuffix("… · 1 g"))
        #expect(emoji.dropLast("… · 1 g".count).allSatisfy { $0 == "👨‍👩‍👧‍👦" })
    }

    // MARK: Installed Extension & Timeline Boundary

    @Test func liveActivityIsSystemAnimatedLocalOnlyAndInTheOneExtension() async throws {
        // Packaged plist enables Live Activities and bundles at most the single widget extension (SideStore 2-App-ID ceiling).
        #expect(Bundle.main.infoDictionary?["NSSupportsLiveActivities"] as? Bool == true)
        if let plugInsURL = Bundle.main.builtInPlugInsURL,
           let items = try? FileManager.default.contentsOfDirectory(at: plugInsURL, includingPropertiesForKeys: nil) {
            let appexCount = items.filter { $0.pathExtension == "appex" }.count
            #expect(appexCount <= 1)
        }

        // Positive: publish a due item into the local ActivityKit boundary at a fixed clock;
        // verify it exposes one local activity whose countdown proceeds deterministically against the fixed timeline with zero push/network calls.
        let due = try await Self.due()
        let kit = SimActivityKit()
        let controller = GooseLiveActivityController(driver: kit)
        let active = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: false, due: due))
        let fixedStart = Date(timeIntervalSince1970: TimeInterval(Self.t0 + 60))
        await controller.sync(active, now: fixedStart)
        let liveCount = await kit.live.count
        let maxLive = await kit.maxLive
        #expect(liveCount == 1 && maxLive == 1)
        #expect(await controller.current == active)

        let remainingAtStart = active.state.curveEnd.timeIntervalSince(fixedStart)
        let remainingAfterTenMin = active.state.curveEnd.timeIntervalSince(fixedStart.addingTimeInterval(600))
        let remainingAfterHour = active.state.curveEnd.timeIntervalSince(fixedStart.addingTimeInterval(3_600))
        #expect(remainingAtStart > remainingAfterTenMin && remainingAfterTenMin > remainingAfterHour && remainingAfterHour > 0)

        // TakeDoseIntent runs in-process without opening the app or creating any network task.
        #expect(TakeDoseIntent.openAppWhenRun == false)

        // Negative control: remove the activity item and require the presentation to end immediately without a replacement.
        await controller.sync(nil, now: fixedStart.addingTimeInterval(120))
        #expect(await kit.live.isEmpty)
        #expect(await controller.current == nil)
        #expect(await kit.starts == 1)
    }

    // MARK: Driver double

    enum Call: Equatable {
        case start(GooseDoseActivityAttributes, GooseDoseActivityAttributes.ContentState)
        case update(GooseDoseActivityAttributes.ContentState)
        case end(Date)
        case endAllImmediately
    }

    actor RecordingDriver: GooseLiveActivityDriver {
        var enabled: Bool
        var refuses: Bool
        private(set) var calls: [Call] = []

        func set(enabled: Bool, refuses: Bool) {
            self.enabled = enabled
            self.refuses = refuses
        }

        init(enabled: Bool, refuses: Bool = false) {
            self.enabled = enabled
            self.refuses = refuses
        }

        func isEnabled() async -> Bool { enabled }

        func start(_ attributes: GooseDoseActivityAttributes, _ state: GooseDoseActivityAttributes.ContentState) async -> Bool {
            calls.append(.start(attributes, state))
            return !refuses
        }

        func update(_ state: GooseDoseActivityAttributes.ContentState) async { calls.append(.update(state)) }
        func end(dismissalDate: Date) async { calls.append(.end(dismissalDate)) }
        func endAllImmediately() async { calls.append(.endAllImmediately) }
    }
}

extension GooseLiveActivityContractTests {
    @Test func previousActivityDecodesButCannotOfferAnUnseenDose() async throws {
        let due = try await Self.due()
        let shown = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: false, due: due))
        let data = try JSONEncoder().encode(shown.state)
        var legacy = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        for key in ["dueLabel", "notice", "isCut"] { legacy.removeValue(forKey: key) }
        let state = try JSONDecoder().decode(GooseDoseActivityAttributes.ContentState.self,
                                             from: JSONSerialization.data(withJSONObject: legacy))
        let old = GooseDoseLiveActivityBuilder.Payload(attributes: shown.attributes, state: state)
        #expect(old.presented(hidden: false, isStale: false).state.dueCard == nil)
        #expect(shown.presented(hidden: false, isStale: true).state.dueCard == nil)
        let hidden = shown.presented(hidden: true, isStale: false)
        #expect(hidden.state.dueCard == nil && hidden.state.dueLabel == nil && hidden.state.peakCanonical == 0)
        #expect(hidden.attributes.compoundId.isEmpty && hidden.attributes.colorSlot == 0)
        #expect(!(try Self.json(hidden)).lowercased().contains("caffeine"))
        var malformed = state
        malformed.onBoardCurve.append(1)
        #expect(!malformed.isWithinPayloadBudget)
        #expect(GooseDoseLiveActivityBuilder.fitted(malformed) == nil)
    }

    @Test func privateColdLaunchClearsEarlierNamedActivityOnReadFailure() async throws {
        let driver = RecordingDriver(enabled: true)
        let controller = GooseLiveActivityController(driver: driver, privacyRequired: { true })
        await controller.sync(.unavailable, now: Self.raceNow, generation: 1)
        #expect(await driver.calls == [.endAllImmediately])
        let named = try #require(Self.payload([try Self.caffeine("d1", at: Self.t0)], now: Self.t0 + 60, hide: false))
        await controller.sync(named, now: Self.raceNow, generation: 2)
        #expect(await controller.current == named.presented(hidden: true, isStale: false))
    }
}
