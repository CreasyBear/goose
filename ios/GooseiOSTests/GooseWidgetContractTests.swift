import Foundation
import GooseBiohack
import GooseAppState
import GooseCore
import SwiftUI
import Testing
import WidgetKit
import struct WhoopProtocol.HRSample
import struct WhoopProtocol.Streams
import WhoopStore
@testable import GooseiOS

/// The widget's intent work (`GooseWidgetActionRunner`) on a real store file and App Group-style defaults, the
/// cross-process Darwin ping, the name redaction, and the D49-1 N4 / N6 closures.
struct GooseWidgetContractTests {
    static let nowSec: Int64 = 1_765_000_000
    static let zone = TimeZone(identifier: "Australia/Brisbane")!

    /// A scratch "App Group": a store directory with a caffeine schedule and 1 g of supply, and a private defaults suite.
    private struct Group {
        let dir: URL
        let suite: String
        let defaults: UserDefaults

        init() throws {
            dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-widget-\(UUID().uuidString)")
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            suite = "goose.tests.widget.\(UUID().uuidString)"
            defaults = try #require(UserDefaults(suiteName: suite))
            defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            try GooseDosePrefs(defaults: defaults, directory: dir).setNativeAvailable(true)
        }

        var path: String { dir.appendingPathComponent(WidgetSnapshot.biohackFileName).path }

        func appStore() throws -> SqliteBiohackStore {
            try SqliteBiohackStore(path: path, zone: .timeZone(GooseWidgetContractTests.zone), clock: { GooseWidgetContractTests.nowSec },
                                   observesSuspensionNotifications: true)
        }

        /// With names shown: a card that hides the dose offers no Take.
        func seed() async throws {
            GooseDosePrefs(defaults: defaults).hideCompoundNames = false
            let store = try appStore()
            try await store.upsertSchedule(try DoseSchedule(
                id: "s1", compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: GooseWidgetContractTests.nowSec - 2 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365)]))
            try await store.upsertInventory(try PkInventoryItem(compoundId: PkCompoundCatalog.caffeine.id, unitLabel: "mg", remainingAmount: 1_000))
        }

        func runner(atMs: Int64 = GooseWidgetContractTests.nowSec * 1_000) -> GooseWidgetActionRunner {
            GooseWidgetActionRunner(storeDirectory: dir, prefs: GooseDosePrefs(defaults: defaults), timeZone: GooseWidgetContractTests.zone, nowMs: { atMs })
        }

        /// A tap on Take, with what the card has that is drawn at `atMs`.
        func take(atMs: Int64 = GooseWidgetContractTests.nowSec * 1_000, dayIso: String) async -> IntakeCommitResult? {
            let runner = runner(atMs: atMs), card = await runner.snapshot()?.takeable?.card
            return await runner.take(scheduleId: "s1", dayIso: dayIso, card: card)
        }

        func cleanup() {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: dir)
        }
    }

    private var dayIso: String { DoseDueSlots.logicalDay(nowSec: Self.nowSec, zone: .timeZone(Self.zone)).description }

    /// A widget that cannot read the stores shows what it had until that is over, and then says so.
    @Test func aHeldSnapshotEndsWithItsTime() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let shown = try #require(await group.runner().snapshot()), prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        let zone = PkZone.timeZone(Self.zone), wake = try #require(shown.wakeAtSec)
        #expect(prefs.held(nowSec: wake - 1, zone: zone) == shown)
        let over = try #require(prefs.held(nowSec: wake, zone: zone))
        #expect(over.shut != nil && over.due.isEmpty && over.takeable == nil)
    }

    // MARK: Darwin sync

    @Test func darwinPingReachesAnObserverWithinASecond() async throws {
        let name = "io.github.creasybear.goose.tests.\(UUID().uuidString)"
        let changes = GooseDarwinSync.changes(name)
        let clock = ContinuousClock()
        let start = clock.now
        let received = Task {
            var it = changes.makeAsyncIterator()
            return await it.next() != nil
        }
        GooseDarwinSync.post(name)
        let timeout = Task { try await Task.sleep(for: .seconds(1)); received.cancel() }
        #expect(await received.value)
        timeout.cancel()
        #expect(clock.now - start <= .seconds(1))
        #expect(GooseDarwinSync.biohackChanged == "io.github.creasybear.goose.biohack.changed")
    }

    @Test func widgetTakePostsTheBiohackPingAndTheAppStoreSeesTheRow() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let app = try group.appStore()
        let changes = GooseDarwinSync.changes()
        let pinged = Task {
            var it = changes.makeAsyncIterator()
            return await it.next() != nil
        }
        let timeout = Task { try await Task.sleep(for: .seconds(1)); pinged.cancel() }
        let result = await group.take(dayIso: dayIso)
        guard case .committed(let receipt)? = result else { Issue.record("take: \(String(describing: result))"); return }
        #expect(await pinged.value)
        timeout.cancel()
        #expect(try await app.findDoseByExternalRef(receipt.slotKey)?.id == receipt.doseId)
    }

    // MARK: Intents

    @Test func takeIsIdempotentAndUndoRestoresStock() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        guard case .committed(let receipt)? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        // The published snapshot offers Undo (and no second Take), from the receipt the intent kept.
        let prefs = GooseDosePrefs(defaults: group.defaults)
        let afterTake = try #require(prefs.snapshot)
        #expect(afterTake.takeable == nil && afterTake.undo?.doseId == receipt.doseId)
        #expect(afterTake.wakeAtSec == (receipt.undoClosesAtMs + 999) / 1_000)
        let payload = try #require(afterTake.undoPayload)

        #expect(await group.take(dayIso: dayIso) == .alreadyLogged)
        let afterDuplicate = try #require(prefs.snapshot)
        #expect(afterDuplicate.takeable == nil && afterDuplicate.undo?.doseId == receipt.doseId)
        #expect(afterDuplicate.notice?.notice == .alreadyLogged && afterDuplicate.wakeAtSec == Self.nowSec + 300)
        let app = try group.appStore()
        #expect(try await app.listAllDoses().count == 1)
        #expect(try await app.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 800)

        #expect(await group.runner(atMs: receipt.committedAtMs + 60_000).undo(receiptPayload: payload) == .done)
        #expect(try await app.listAllDoses().isEmpty)
        #expect(try await app.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 1_000)
        #expect(prefs.receipt(nowMs: receipt.committedAtMs + 60_000) == nil)
        #expect(prefs.snapshot?.takeable?.scheduleId == prefs.scheduleToken("s1") && prefs.snapshot?.undo == nil)
    }

    /// A tap stores the dose that its card was drawn for, or nothing.
    @Test func takeStoresTheDoseItsCardStoodForOrNothing() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let app = try group.appStore(), old = try #require(await group.runner().snapshot()?.takeable)
        #expect(old.number == 200 && old.card?.hasPrefix("dose-") == true)
        #expect(await group.runner().take(scheduleId: "s1", dayIso: dayIso, card: nil) == nil)

        // The plan is changed while the card is on the Lock Screen.
        try await app.upsertSchedule(try DoseSchedule(
            id: "s1", compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: Self.nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(300, .mg), intervalHours: 24, durationDays: 365)]))
        #expect(await group.runner().take(scheduleId: "s1", dayIso: dayIso, card: old.card) == nil)
        #expect(try await app.listAllDoses().isEmpty)
        // The tap says so, and the card is a new one with the dose that is due now.
        let answered = try #require(GooseDosePrefs(defaults: group.defaults).snapshot)
        #expect(answered.notice?.notice == .outOfDate && answered.takeable?.number == 300 && answered.takeable?.card != old.card)
        // Nor while names are hidden: the card shows no dose, so it has none to give back.
        let prefs = GooseDosePrefs(defaults: group.defaults)
        prefs.hideCompoundNames = true
        let hidden = try #require(await group.runner().snapshot())
        #expect(hidden.dueNow.count == 1 && hidden.takeable == nil && hidden.snoozable != nil)
        prefs.hideCompoundNames = false
        guard case .committed? = await group.take(dayIso: dayIso) else { Issue.record("the dose on the card was not stored"); return }
        #expect(try await app.listAllDoses().map(\.doseAmount) == [300])
    }

    /// Every tap on Take stores the dose or says why not, for five minutes or until one stores it. A card from before an update has no card.
    @Test func aTakeThatStoresNothingSaysWhy() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir), runner = group.runner()
        _ = await runner.snapshot()
        func said() -> GooseTakeNotice? { prefs.snapshot?.notice?.notice }

        #expect(await runner.take(scheduleId: "s1", dayIso: dayIso, card: nil) == nil)
        #expect(said() == .outOfDate && prefs.snapshot?.takeable != nil)
        #expect(prefs.snapshot?.wakeAtSec == Self.nowSec + 300, "the card is drawn again when the notice is over")
        #expect(await group.runner(atMs: (Self.nowSec + 300) * 1_000).snapshot()?.notice == nil)

        #expect(await runner.take(scheduleId: "s1", dayIso: "2025-12-05", card: nil) == .notTakeable)
        #expect(said() == .notDue)
        guard case .committed? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        #expect(said() == nil)
        #expect(await group.take(dayIso: dayIso) == .alreadyLogged)
        #expect(said() == .alreadyLogged)

        let failed = try Group()
        defer { failed.cleanup() }
        let failedPrefs = GooseDosePrefs(defaults: failed.defaults, directory: failed.dir)
        let last = try #require(prefs.snapshot)
        failedPrefs.hideCompoundNames = last.hideCompoundNames
        let file = URL(fileURLWithPath: failed.path)
        let damaged = Data(repeating: 0xFF, count: 4_096)
        try damaged.write(to: file)
        let generation = try #require(failedPrefs.externalGeneration)
        try #require(last.generation == generation)
        try #require(failedPrefs.save(last))
        failedPrefs.say(.alreadyLogged, atMs: Self.nowSec * 1_000)
        let receipt = IntakeUndoReceipt(doseId: "d", slotKey: "", scheduleId: "s1", compoundId: "caffeine", compoundName: "Caffeine", creditedStock: 0,
                                        committedAtMs: Self.nowSec * 1_000)
        let payload = String(decoding: try JSONEncoder().encode(receipt), as: UTF8.self)
        let unavailable = failed.runner()
        // No journal means no admission, even with a host marker. The old card stays private.
        try FileManager.default.removeItem(at: file)
        #expect(failedPrefs.nativeAvailable && failedPrefs.externalGeneration == nil)
        #expect(await unavailable.take(scheduleId: "s1", dayIso: dayIso, card: "dose-1") == nil)
        let barredSnooze = await unavailable.snooze(slot: "slot")
        #expect(!barredSnooze)
        #expect(await unavailable.undo(receiptPayload: payload) == nil)
        #expect(await unavailable.snapshot() == nil)
        #expect(await unavailable.notice == nil)
        #expect(failedPrefs.snapshot == last)
        #expect(failedPrefs.notice(nowMs: Self.nowSec * 1_000)?.notice == .alreadyLogged)
        #expect(!FileManager.default.fileExists(atPath: file.path))

        // Admission succeeds again, but SQLite cannot open the malformed journal.
        try damaged.write(to: file)
        try #require(failedPrefs.externalGeneration == generation)
        let take = await unavailable.take(scheduleId: "s1", dayIso: dayIso, card: "dose-1")
        #expect(take == nil)
        #expect(failedPrefs.snapshot?.notice?.notice == .notRead)
        #expect(await unavailable.notice == .notRead)
        let snoozed = await unavailable.snooze(slot: "slot")
        #expect(!snoozed)
        #expect(failedPrefs.snapshot?.notice?.notice == .snoozeNotRead)
        #expect(await unavailable.notice == .snoozeNotRead)
        let undo = await unavailable.undo(receiptPayload: payload)
        #expect(undo == nil)
        #expect(failedPrefs.snapshot?.notice?.notice == .undoNotRead)
        #expect(await unavailable.notice == .undoNotRead)
        let held = try #require(failedPrefs.snapshot)
        #expect(held.isHeld == true && held.takeable == nil && held.snoozable == nil && held.undo == nil)
        #expect(await !group.runner(atMs: Self.nowSec * 1_000).snooze(slot: "not due") && said() == .notSnoozed)
        #expect(GooseTakeNotice.allCases.allSatisfy { !$0.text.lowercased().contains("caffeine") })
    }

    @Test func undoPastTheWindowIsRefusedAndKeepsTheDose() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        guard case .committed(let receipt)? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        let payload = try #require(String(data: try JSONEncoder().encode(receipt), encoding: .utf8))
        let late = group.runner(atMs: receipt.committedAtMs + IntakeCommit.undoWindowMs)
        #expect(await late.undo(receiptPayload: payload) == .tooLate)
        #expect(GooseDosePrefs(defaults: group.defaults).snapshot?.notice?.notice == .undoIsOver)
        #expect(try await group.appStore().listAllDoses().map(\.id) == [receipt.doseId])
        #expect(try await group.appStore().getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 800)
        #expect(await late.undo(receiptPayload: "not a receipt") == nil)
    }

    /// Taken on the widget as 200 mg, put right in the app to 150 mg, and then Undo on the widget. The dose and the edit both went.
    @Test func undoOnTheWidgetKeepsADoseThatWasChangedInTheAppSince() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        guard case .committed(let receipt)? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        let prefs = GooseDosePrefs(defaults: group.defaults), payload = try #require(prefs.snapshot?.undoPayload), app = try group.appStore()
        var dose = try #require(try await app.getDoseById(receipt.doseId))
        dose.doseAmount = 150
        dose.doseMg = 150
        try await app.updateDose(dose)

        guard case .changedSince(_, let name, _)? = await group.runner(atMs: receipt.committedAtMs + 60_000).undo(receiptPayload: payload) else {
            Issue.record("the edit was lost"); return
        }
        #expect(name.contains("150") && name.contains("Caffeine"))
        #expect(try await app.listAllDoses().map(\.doseAmount) == [150])
        #expect(try await app.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 850)
        // The card says why, and offers no Undo that would be refused again.
        #expect(prefs.snapshot?.notice?.notice == .changedSince && prefs.snapshot?.undo == nil)
    }

    /// Snooze, then Take three minutes later, then Undo two minutes after that (TODAY-079).
    @Test func aSnoozedDoseStaysDueAndTakeEndsItsSnooze() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults), zone = PkZone.timeZone(Self.zone)
        prefs.hideCompoundNames = false
        #expect(await group.runner().snooze(slot: prefs.slotToken("sched:s1:2025-12-05")) == false, "the button of the day before")
        #expect(await group.runner().snooze(slot: prefs.snapshot?.snoozable?.slot))
        let snoozed = try #require(prefs.snapshot)
        #expect(snoozed.takeable?.snoozedUntilSec == Self.nowSec + 900 && snoozed.dueNow.count == 1)
        #expect(snoozed.snoozable == nil, "Snooze is offered while it lasts")
        // The widget's own row with the amount, and the words of a card without it.
        #expect(snoozed.when(zone: zone, locked: false) == "200 mg, snoozed until 16:01")
        #expect(snoozed.when(zone: zone, locked: true) == "Due since 15:46, snoozed until 16:01")

        guard case .committed? = await group.take(atMs: (Self.nowSec + 180) * 1_000, dayIso: dayIso) else {
            Issue.record("a snoozed dose cannot be taken")
            return
        }
        #expect(prefs.snapshot?.due.isEmpty == true)
        #expect(prefs.snapshot?.when(zone: zone, locked: false) == "200 mg, next Sun 7 Dec, 15:46")
        #expect(prefs.snapshot?.when(zone: zone, locked: true) == "Next Sun 7 Dec, 15:46")
        let payload = try #require(prefs.snapshot?.undoPayload)
        #expect(await group.runner(atMs: (Self.nowSec + 300) * 1_000).undo(receiptPayload: payload) == .done)
        let back = try #require(prefs.snapshot)
        #expect(back.takeable?.scheduleId == prefs.scheduleToken("s1") && back.takeable?.snoozedUntilSec == nil && back.snoozable != nil)
    }

    /// The build before kept the snoozes in the settings. They go to the journal once, and none is lost for a dose that is not due yet.
    @Test func theSnoozesOfTheBuildBeforeGoToTheJournalOnce() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults), until = Self.nowSec + 600
        prefs.oldSnoozes = [prefs.slotToken("sched:s1:\(dayIso)"): until, "dose-of-another": until]
        #expect(await group.runner().snapshot()?.due.map(\.snoozedUntilSec) == [until])
        #expect(prefs.oldSnoozes == ["dose-of-another": until])
        #expect(await group.runner(atMs: until * 1_000).snapshot()?.due.map(\.snoozedUntilSec) == [nil])
        #expect(prefs.oldSnoozes.isEmpty)
        #expect(await group.runner().snooze(slot: nil) == false, "a button that the build before drew")
    }

    @Test func namesStayOutOfTheSnapshotUntilTheOwnerOptsIn() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults)
        guard case .committed? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        group.defaults.removeObject(forKey: GooseDosePrefs.hideCompoundNamesKey)
        #expect(prefs.hideCompoundNames) // on by default, like Android DoseLoopPrefs
        _ = await group.runner().snapshot()
        let hidden = try #require(group.defaults.data(forKey: GooseDosePrefs.snapshotKey))
        let hiddenText = try #require(String(data: hidden, encoding: .utf8)).lowercased()
        #expect(!hiddenText.contains("caffeine") && !hiddenText.contains("\"number\"") && !hiddenText.contains("\"unit\""))
        #expect(prefs.snapshot?.undoLabel == "Logged")
        #expect(prefs.snapshot?.undoPayload?.lowercased().contains("caffeine") == false)

        // Before the take: "1 due · Scheduled" hidden, the name when shown, and the amount in the line under it.
        let fresh = try Group()
        defer { fresh.cleanup() }
        try await fresh.seed()
        GooseDosePrefs(defaults: fresh.defaults).hideCompoundNames = true
        let nameless = try #require(await fresh.runner().snapshot())
        #expect(nameless.headline == "1 due · Scheduled")
        #expect(nameless.due.map(\.number) == [nil] && nameless.takeable?.number == nil && nameless.takeable?.unit == nil)
        #expect(nameless.when(zone: .timeZone(Self.zone), locked: false) == "Due since 15:46")
        GooseDosePrefs(defaults: fresh.defaults).hideCompoundNames = false
        let shown = await fresh.runner().snapshot()
        #expect(shown?.headline == "Caffeine")
        #expect(shown?.when(zone: .timeZone(Self.zone), locked: false) == "200 mg, due since 15:46")
        #expect(shown?.takeable?.compoundId == PkCompoundCatalog.caffeine.id)
    }

    @MainActor
    private func renderMediumWidget(_ snapshot: GooseDoseWidgetSnapshot?, scheme: ColorScheme,
                                    redaction: RedactionReasons = []) throws -> (width: Int, height: Int, pixels: Data) {
        let view = DoseWidgetContent(snapshot: snapshot, family: .systemMedium,
                                     unavailableLabel: "Open Goose to finish setup", showsBackground: true)
            .frame(width: 329, height: 155)
            .background(Color(goose: GooseColorRoles.dark.surfaceVoid))
            .environment(\.widgetRenderingMode, .fullColor)
            .environment(\.colorScheme, scheme)
            .redacted(reason: redaction)
        let image = try #require(ImageRenderer(content: view).cgImage)
        let pixels = try #require(image.dataProvider?.data)
        return (image.width, image.height, pixels as Data)
    }

    @MainActor
    @Test func noAppGroupFailsClosed() async throws {
        // Isolated app store with a synthetic due item, completely detached from the missing-App-Group widget runner.
        let appGroup = try Group()
        defer { appGroup.cleanup() }
        try await appGroup.seed()

        let runner = GooseWidgetActionRunner(storeDirectory: nil, prefs: nil)
        #expect(await !runner.isAvailable)
        #expect(await runner.take(scheduleId: "s1", dayIso: dayIso, card: "dose-1") == nil)
        #expect(await runner.snooze(slot: "dose-1") == false)
        let missingSnapshot = await runner.snapshot()
        #expect(missingSnapshot == nil)
        #expect(try await appGroup.appStore().listAllDoses().isEmpty)

        // Mounted DoseWidgetContent without an App Group renders the unavailable setup prompt and offers zero actions.
        let unavailable = try renderMediumWidget(missingSnapshot, scheme: .dark)

        // Negative control: enable the isolated shared group containing the due item; widget now exposes the due action.
        let connectedSnapshot = try #require(await appGroup.runner().snapshot())
        #expect(connectedSnapshot.takeable != nil && connectedSnapshot.snoozable != nil)
        let connected = try renderMediumWidget(connectedSnapshot, scheme: .dark)
        #expect(unavailable.width == connected.width)
        #expect(unavailable.height == connected.height)
        #expect(unavailable.pixels != connected.pixels)
    }

    @Test func intentsRunInTheWidgetProcessThroughTheRunner() async throws {
        // All three intents run in the widget extension process without activating the app UI.
        #expect(TakeDoseIntent.openAppWhenRun == false)
        #expect(SnoozeDoseIntent.openAppWhenRun == false)
        #expect(UndoDoseIntent.openAppWhenRun == false)

        // Arm 1: Take via TakeDoseIntent parameters writes one target dose; Undo via UndoDoseIntent parameters restores stock; replay is idempotent.
        let takeArm = try Group()
        defer { takeArm.cleanup() }
        try await takeArm.seed()
        let app = try takeArm.appStore()
        let prefs = GooseDosePrefs(defaults: takeArm.defaults)
        let caffeine = PkCompoundCatalog.caffeine.id
        #expect(try await app.getInventory(caffeine)?.remainingAmount == 1_000)
        let takeShown = try #require(await takeArm.runner().snapshot()?.takeable)
        let card = try #require(takeShown.card)
        let takeIntent = TakeDoseIntent(scheduleId: takeShown.scheduleId, dayIso: dayIso, card: card)
        let committed = await takeArm.runner().take(scheduleId: takeIntent.scheduleId, dayIso: takeIntent.dayIso, card: takeIntent.card)
        guard case .committed(let receipt)? = committed else { Issue.record("Expected widget Take commit"); return }
        #expect(receipt.widgetRequestId != nil && receipt.creditedStock == 200)
        let original = try await app.listAllDoses()
        #expect(original.map(\.id) == [receipt.doseId])
        #expect(original.first?.externalRefId == receipt.slotKey && original.first?.doseAmount == 200)
        #expect(try await app.getInventory(caffeine)?.remainingAmount == 800)
        let published = try #require(prefs.snapshot?.undo)
        #expect(published == prefs.outward(receipt))
        let validPayload = try #require(prefs.snapshot?.undoPayload)

        // Redelivering this exact card returns its original commit, even from a later runner.
        let replayed = await takeArm.runner(atMs: receipt.committedAtMs + 500).take(
            scheduleId: takeIntent.scheduleId, dayIso: takeIntent.dayIso, card: takeIntent.card)
        #expect(replayed == .committed(receipt))
        #expect(prefs.storedReceipt == published && prefs.snapshot?.undo == published)
        #expect(try await app.listAllDoses() == original)
        #expect(try await app.getInventory(caffeine)?.remainingAmount == 800)

        // Even with the correct dose, slot and timestamp, a different request cannot spend this Undo.
        var fields = try #require(try JSONSerialization.jsonObject(with: Data(validPayload.utf8)) as? [String: Any])
        fields["widgetRequestId"] = "wrong"
        let wrongRequest = String(decoding: try JSONSerialization.data(withJSONObject: fields), as: UTF8.self)
        let wrongDose = #"{"doseId":"wrong","slotKey":"wrong","scheduleId":"s1","compoundId":"caffeine","compoundName":"Caffeine","creditedStock":0,"committedAtMs":0}"#
        for payload in [wrongRequest, wrongDose] {
            let badUndo = UndoDoseIntent(receiptPayload: payload)
            #expect(await takeArm.runner(atMs: receipt.committedAtMs + 1_000).undo(receiptPayload: badUndo.receiptPayload) == nil)
            #expect(prefs.snapshot?.notice?.notice == .changedSince && prefs.storedReceipt == published)
            #expect(try await app.listAllDoses() == original)
            #expect(try await app.getInventory(caffeine)?.remainingAmount == 800)
        }

        // Use the Undo issued before replay.
        let undoIntent = UndoDoseIntent(receiptPayload: validPayload)
        #expect(await takeArm.runner(atMs: receipt.committedAtMs + 5_000).undo(receiptPayload: undoIntent.receiptPayload) == .done)
        #expect(try await app.listAllDoses().isEmpty)
        #expect(try await app.getInventory(caffeine)?.remainingAmount == 1_000)
        #expect(prefs.storedReceipt == nil && prefs.snapshot?.undo == nil)
        try await app.close()

        // Arm 2: Snooze via SnoozeDoseIntent parameters moves only the due reminder with zero taken rows; absent slot is refused.
        let snoozeArm = try Group()
        defer { snoozeArm.cleanup() }
        try await snoozeArm.seed()
        let absentSnooze = SnoozeDoseIntent(slot: "dose-absent-slot")
        #expect(await snoozeArm.runner().snooze(slot: absentSnooze.slot) == false)

        let validSlot = try #require(await snoozeArm.runner().snapshot()?.snoozable?.slot)
        let snoozeIntent = SnoozeDoseIntent(slot: validSlot)
        #expect(await snoozeArm.runner().snooze(slot: snoozeIntent.slot))
        #expect(try await snoozeArm.appStore().listAllDoses().isEmpty)
        #expect(await snoozeArm.runner().snapshot()?.due.first?.snoozedUntilSec == Self.nowSec + 900)
    }

    @Test func hideDoseNamesSettingIsTheWidgetsKey() throws {
        let suite = "goose.tests.prefs.\(UUID().uuidString)"
        let defaults = try #require(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        #expect(GooseAppPrefs(defaults: defaults).hideDoseNames)
        var prefs = GooseAppPrefs(defaults: defaults)
        prefs.hideDoseNames = false
        prefs.save(to: defaults)
        #expect(defaults.object(forKey: GooseDosePrefs.hideCompoundNamesKey) as? Bool == false)
        #expect(!GooseDosePrefs(defaults: defaults).hideCompoundNames)
    }

    // MARK: D49-1 N4

    @Test func oneWhoopStorePerProcess() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-whoop-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("whoop.sqlite").path
        let opens = OpenCounter()
        let handle = GooseWhoopStoreHandle {
            await opens.bump()
            return try await WhoopStore(path: path)
        }
        async let a = handle.store()
        async let b = handle.store()
        async let c = handle.store()
        let stores = try await [a, b, c]
        #expect(stores.allSatisfy { $0 === stores[0] })
        #expect(try await handle.store() === stores[0])
        #expect(await opens.count == 1)

        // Foreground coordinator and strap offload writer share the single handle and observe consistent committed snapshots.
        let coordinator = GooseStoreCoordinator(
            whoopHandle: handle,
            openBiohack: { try SqliteBiohackStore(path: nil, zone: .utc, clock: { Self.nowSec }) }
        )
        let sharedStore = stores[0]
        defer { try? sharedStore.close() }
        var initialStream = Streams()
        initialStream.hr = [HRSample(ts: Int(Self.nowSec - 120), bpm: 61)]
        _ = try await sharedStore.insert(initialStream, deviceId: "my-whoop", clock: .strapClockRaw)

        let sampleTs = Int(Self.nowSec - 120)
        async let fgRead = coordinator.withStrapStore { store, _ in
            try await store.hrSamples(deviceId: "my-whoop", from: sampleTs, to: sampleTs, limit: 1).first?.bpm
        }
        async let offloadRead = handle.store().hrSamples(deviceId: "my-whoop", from: sampleTs, to: sampleTs, limit: 1).first?.bpm
        let (fgBpm, offloadBpm) = try await (fgRead, offloadRead)
        #expect(fgBpm == 61 && offloadBpm == 61)
        #expect(await opens.count == 1)

        // Subsequent commit is immediately observable to both the shared reader and a widget read-only handle.
        var nextStream = Streams()
        nextStream.hr = [HRSample(ts: Int(Self.nowSec - 60), bpm: 64)]
        _ = try await sharedStore.insert(nextStream, deviceId: "my-whoop", clock: .strapClockRaw)
        let refreshedCount = try await coordinator.withStrapStore { store, _ in
            (try await store.hrFingerprint(deviceId: "my-whoop", from: 0, to: Int(Self.nowSec))).count
        }
        #expect(refreshedCount == 2)

        let widgetReadOnly = try WhoopStore.readOnly(path: path)
        defer { try? widgetReadOnly.close() }
        let widgetObserved = try await widgetReadOnly.hrSamples(
            deviceId: "my-whoop",
            from: Int(Self.nowSec - 120),
            to: Int(Self.nowSec),
            limit: 10
        )
        #expect(widgetObserved.map(\.bpm) == [61, 64])

        // Negative control: a refused write on the widget read-only handle exposes zero partial state,
        // and cancelling one reader leaves the shared coordinator reader and read-only handle valid.
        await #expect(throws: (any Error).self) {
            _ = try await widgetReadOnly.insert(
                Streams(hr: [HRSample(ts: Int(Self.nowSec), bpm: 99)]),
                deviceId: "my-whoop",
                clock: .strapClockRaw
            )
        }

        let cancelledReader = Task {
            try Task.checkCancellation()
            return (try await handle.store().hrFingerprint(deviceId: "my-whoop", from: 0, to: Int(Self.nowSec))).count
        }
        cancelledReader.cancel()
        _ = try? await cancelledReader.value

        let survivingCount = try await coordinator.withStrapStore { store, _ in
            (try await store.hrFingerprint(deviceId: "my-whoop", from: 0, to: Int(Self.nowSec))).count
        }
        let survivingReadOnlyCount = (try await widgetReadOnly.hrFingerprint(deviceId: "my-whoop", from: 0, to: Int(Self.nowSec))).count
        #expect(survivingCount == 2 && survivingReadOnlyCount == 2)
        #expect(await opens.count == 1)
    }

    @Test func whoopStoreHandleRetriesAfterAFailedOpen() async throws {
        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-whoop-\(UUID().uuidString)")
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: dir) }
        let path = dir.appendingPathComponent("whoop.sqlite").path
        let opens = OpenCounter()
        // The first open fails the way a data-protected file does before first unlock; the handle must not keep that.
        let handle = GooseWhoopStoreHandle {
            if await opens.bump() == 1 { throw CocoaError(.fileReadNoPermission) }
            return try await WhoopStore(path: path)
        }
        await #expect(throws: CocoaError.self) { try await handle.store() }
        let store = try await handle.store()
        defer { try? store.close() }
        #expect(try await handle.store() === store)
        #expect(await opens.count == 2)
    }

    private actor OpenCounter {
        var count = 0
        @discardableResult
        func bump() -> Int {
            count += 1
            return count
        }
    }

    // MARK: D50 N2

    /// An Android-made schedule id (`DoseScheduleBuilder.kt`: `sched_<compoundId>_<hex>`) names its compound, so with names
    /// hidden it must not reach the snapshot, an intent parameter or anything kept in the App Group defaults.
    @Test func androidScheduleIdsNeverLeaveTheStoreWhileNamesAreHidden() async throws {
        let group = try Group()
        defer { group.cleanup() }
        let androidId = "sched_caffeine_0001"
        let store = try group.appStore()
        try await store.upsertSchedule(try DoseSchedule(
            id: androidId, compoundId: PkCompoundCatalog.caffeine.id, startEpochSec: Self.nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24, durationDays: 365)]))
        try await store.upsertInventory(try PkInventoryItem(compoundId: PkCompoundCatalog.caffeine.id, unitLabel: "mg", remainingAmount: 1_000))
        let prefs = GooseDosePrefs(defaults: group.defaults)
        #expect(prefs.hideCompoundNames)

        func everythingKept() throws -> String {
            let domain = group.defaults.persistentDomain(forName: group.suite) ?? [:]
            var text = "\(domain)"
            for case let data as Data in domain.values { text += String(decoding: data, as: UTF8.self) }
            return text.lowercased()
        }
        var intentParameters: [String] = []

        // Due: Snooze carries the token of its slot, which resolves back at tap time. Take is not offered for a dose that is not shown.
        let due = try #require(await group.runner().snapshot())
        let token = try #require(due.due.first?.scheduleId)
        #expect(token == prefs.scheduleToken(androidId) && token.hasPrefix("dose-") && due.takeable == nil)
        let slot = try #require(due.snoozable?.slot)
        intentParameters += [token, slot]
        #expect(await group.runner().snooze(slot: slot))
        let snoozed = try #require(prefs.snapshot)
        #expect(snoozed.due.map(\.snoozedUntilSec) == [Self.nowSec + 900])
        #expect(try everythingKept().contains(token))

        // Taken after the snooze, from a card that was drawn while names were shown. They are hidden again at the tap: the receipt kept
        // and the Undo payload are tokenised too.
        let later = group.runner(atMs: (Self.nowSec + 900) * 1_000)
        prefs.hideCompoundNames = false
        let afterSnooze = try #require(await later.snapshot())
        prefs.hideCompoundNames = true
        let takeToken = try #require(afterSnooze.takeable?.scheduleId)
        guard case .committed(let receipt)? = await later.take(scheduleId: takeToken, dayIso: afterSnooze.dayIso, card: afterSnooze.takeable?.card) else {
            Issue.record("no commit")
            return
        }
        #expect(receipt.scheduleId == androidId) // the store's own record keeps the real id
        let taken = try #require(prefs.snapshot)
        let undoPayload = try #require(taken.undoPayload)
        intentParameters.append(undoPayload)
        #expect(taken.undo?.scheduleId == token && taken.undoLabel == "Logged")
        #expect(taken.undo?.creditedStock == 0 && prefs.receipt(nowMs: (Self.nowSec + 960) * 1_000)?.creditedStock == 0) // no amount

        let snapshotData = try #require(group.defaults.data(forKey: GooseDosePrefs.snapshotKey))
        let snapshotJson = String(decoding: snapshotData, as: UTF8.self)
        for haystack in [snapshotJson.lowercased(), try everythingKept()] + intentParameters.map({ $0.lowercased() }) {
            #expect(!haystack.contains("sched_caffeine") && !haystack.contains(androidId) && !haystack.contains("caffeine"))
        }

        // A token no schedule has is refused, and Undo still works from the tokenised payload.
        #expect(await later.take(scheduleId: "dose-000000000000000000000000", dayIso: afterSnooze.dayIso, card: nil) == .notTakeable)
        #expect(await later.undo(receiptPayload: undoPayload) == .done)
    }

    @Test func expiredUndoReceiptIsClearedWhenTheSnapshotIsBuilt() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        guard case .committed(let receipt)? = await group.take(dayIso: dayIso) else { Issue.record("no commit"); return }
        #expect(group.defaults.data(forKey: GooseDosePrefs.receiptKey) != nil)
        _ = await group.runner(atMs: receipt.committedAtMs + IntakeCommit.undoWindowMs - 1).snapshot()
        #expect(group.defaults.data(forKey: GooseDosePrefs.receiptKey) != nil)
        let closed = await group.runner(atMs: receipt.committedAtMs + IntakeCommit.undoWindowMs).snapshot()
        #expect(closed?.undo == nil)
        #expect(group.defaults.data(forKey: GooseDosePrefs.receiptKey) == nil)
    }

    @Test func scheduleTokensAreKeyedPerInstallAndStable() throws {
        let a = try Group(), b = try Group()
        defer { a.cleanup(); b.cleanup() }
        let pa = GooseDosePrefs(defaults: a.defaults), pb = GooseDosePrefs(defaults: b.defaults)
        #expect(pa.scheduleToken("s1") == pa.scheduleToken("s1"))
        #expect(pa.scheduleToken("s1") != pa.scheduleToken("s2"))
        #expect(pa.scheduleToken("s1") != pb.scheduleToken("s1")) // no shared dictionary of hashed catalog ids
        #expect(pa.scheduleToken("s1").count == "dose-".count + 24)
    }

    // MARK: D50 n3

    @Test func keyedRowsStayUniqueForValueIdenticalRows() throws {
        let rows = ["a", "b", "a", "a"].keyed { $0 }
        #expect(rows.map(\.id) == ["a", "b", "a#2", "a#3"])
        #expect(Set(rows.map(\.id)).count == rows.count)
        #expect(["a", "b", "a", "a"].keyed { $0 }.map(\.id) == rows.map(\.id)) // same snapshot, same ids
    }

    // MARK: D50 n4

    @MainActor
    @Test func appModelGoesAwayAndStopsObservingWidgetWrites() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()

        let fixedNow = Date(timeIntervalSince1970: TimeInterval(Self.nowSec))
        let coordinator = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore.inMemory() },
            openBiohack: { try group.appStore() },
            clock: { fixedNow }
        )

        weak var released: GooseAppModel?
        var observedSerialAfterWidgetWrite = 0
        do {
            let model = GooseAppModel(
                arguments: [],
                defaults: group.defaults,
                store: coordinator,
                liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                now: { fixedNow },
                readHealth: { .notRequested },
                requestHealth: { .notRequested },
                analysis: GooseAnalysisRunner(store: .inert)
            )
            model.refresh()
            await model.settle()
            let initialSerial = model.bundleSerial
            #expect(model.bundle?.inputs.today.doses.isEmpty == true)

            model.observeWidgetWrites()
            try await Task.sleep(for: .milliseconds(40))

            // Positive: commit a distinguishable widget write (which posts GooseDarwinSync) and verify the live model refreshes and sees it.
            guard case .committed(let receipt)? = await group.take(dayIso: dayIso) else {
                Issue.record("Expected widget Take commit")
                return
            }
            for _ in 0..<80 where model.bundleSerial == initialSerial {
                try await Task.sleep(for: .milliseconds(25))
            }
            await model.settle()
            observedSerialAfterWidgetWrite = model.bundleSerial
            #expect(observedSerialAfterWidgetWrite > initialSerial)
            #expect(model.bundle?.inputs.today.doses.contains { $0.id == receipt.doseId } == true)
            released = model
        }

        // Negative control: after releasing the model, weak reference stays nil and a second Darwin ping produces zero observer side effects.
        #expect(released == nil)
        GooseDarwinSync.post()
        try await Task.sleep(for: .milliseconds(50))
        #expect(released == nil)
    }

    // MARK: Semantic Appearance & Privacy Palette

    @MainActor
    @Test func widgetSourcesCarryNoColourLiterals() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let populated = try #require(await group.runner().snapshot())
        GooseDosePrefs(defaults: group.defaults).hideCompoundNames = true
        let hidden = try #require(await group.runner().snapshot())

        // Semantic foreground/background contrast holds on the widget palette roles.
        func luminance(_ c: RGBA8) -> Double {
            func ch(_ u: UInt8) -> Double {
                let s = Double(u) / 255.0
                return s <= 0.04045 ? s / 12.92 : pow((s + 0.055) / 1.055, 2.4)
            }
            return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
        }
        func contrast(_ a: RGBA8, _ b: RGBA8) -> Double {
            let la = luminance(a), lb = luminance(b)
            return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
        }
        let roles = GooseColorRoles.dark
        #expect(contrast(roles[.contentPrimary], roles[.surfaceVoid]) >= 4.5)
        #expect(contrast(roles[.signalAmber], roles[.surfaceVoid]) >= 3.0)

        // Mount widget content across appearances and privacy states: named and redacted rasters differ in both appearances,
        // and changing theme palette (standard vs pureOled/highContrast) shifts resolved surface/border roles while keeping redaction intact.
        for scheme in [ColorScheme.dark, .light] {
            let namedImage = try renderMediumWidget(populated, scheme: scheme)
            let redactedImage = try renderMediumWidget(hidden, scheme: scheme, redaction: .privacy)
            #expect(namedImage.pixels != redactedImage.pixels)
        }

        let standardRoles = roles.resolved(pureOled: false, highContrast: false)
        let hcOledRoles = roles.resolved(pureOled: true, highContrast: true)
        #expect(standardRoles.surfaceCanvas != hcOledRoles.surfaceCanvas)
        #expect(standardRoles.coreTitleTail != hcOledRoles.coreTitleTail)
        #expect(contrast(hcOledRoles.contentPrimary, hcOledRoles.surfaceCanvas) >= 4.5)
    }
}

extension GooseWidgetContractTests {
    @Test func exactCardReplayAfterTwoReopensRecoversReceiptAndNeverDebitsTwice() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults)
        let shown = try #require(await group.runner().snapshot()?.takeable)
        let card = try #require(shown.card)
        let first = await group.runner().take(scheduleId: shown.scheduleId, dayIso: dayIso, card: card)
        guard case .committed(let receipt)? = first else { Issue.record("Missing receipt"); return }
        let id = try #require(receipt.widgetRequestId)
        // Loss of the publication between SQLite commit and a defaults flush.
        prefs.saveReceipt(nil)
        group.defaults.removeObject(forKey: GooseDosePrefs.snapshotKey)
        for offset: Int64 in [100, 200] {
            let runner = group.runner(atMs: receipt.committedAtMs + offset)
            #expect(await runner.take(scheduleId: shown.scheduleId, dayIso: dayIso, card: card) == first)
            #expect(prefs.storedReceipt?.widgetRequestId == id)
            let store = try group.appStore()
            let doses = try await store.listAllDoses()
            #expect(doses.count == 1)
            let dose = try #require(doses.first)
            #expect(dose.id == receipt.doseId && dose.externalRefId == receipt.slotKey)
            #expect(dose.injectionSite == nil && dose.injectionSiteSource == nil)
            #expect(dose.lotId == nil && dose.presetId == nil)
            #expect(try await store.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 800)
            let pinned = try #require(try await store.existingCommitReceipt(requestId: id, payloadHash: card))
            #expect(pinned.commitUtcMs == receipt.committedAtMs && pinned.insertedDoseIds == [dose.id])
            let expired = IntakeCommit.WidgetAdmission(revision: 0, generation: 0, isCurrent: { false })
            let replay = try await IntakeCommit.$widgetAdmission.withValue(expired) {
                try await store.confirmScheduledStackWithReceipts([], commitUtcMs: receipt.committedAtMs + offset,
                                                                  requestId: id, payloadHash: card)
            }
            #expect(replay == pinned)
            try await store.close()
        }
        let payload = try #require(prefs.snapshot?.undoPayload)
        #expect(await group.runner(atMs: receipt.committedAtMs - 1).undo(receiptPayload: payload) == .tooLate)
        #expect(prefs.storedReceipt?.widgetRequestId == id)
        #expect(await group.runner(atMs: receipt.committedAtMs + 899_999).undo(receiptPayload: payload) == .done)
        #expect(await group.runner().take(scheduleId: shown.scheduleId, dayIso: dayIso, card: card) == nil)
        #expect(try await group.appStore().listAllDoses().isEmpty)
    }

    @Test func olderUndoCannotConsumeOrClearNewerTakeEvenWhenExpired() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults)
        guard case .committed(let first)? = await group.take(dayIso: dayIso) else { Issue.record("No first Take"); return }
        let old = try #require(prefs.snapshot?.undoPayload)
        #expect(await group.runner().undo(receiptPayload: old) == .done)
        guard case .committed(let next)? = await group.take(atMs: first.committedAtMs + 100, dayIso: dayIso)
        else { Issue.record("Retake failed"); return }
        let live = try #require(prefs.snapshot?.undoPayload)
        #expect(first.widgetRequestId != next.widgetRequestId)
        for stamp in [next.committedAtMs, first.committedAtMs + 900_000] {
            #expect(await group.runner(atMs: stamp).undo(receiptPayload: old) == nil)
            #expect(prefs.storedReceipt?.doseId == next.doseId)
            #expect(try await group.appStore().listAllDoses().map(\.id) == [next.doseId])
        }
        #expect(await group.runner(atMs: next.committedAtMs + 899_999).undo(receiptPayload: live) == .done)
    }

    @Test func staleWritesFailInsideConfirmationAndCheckedSnoozeWithoutPartialEffects() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let store = try group.appStore(), zone = PkZone.timeZone(Self.zone)
        let original = try await store.journalRevision()
        let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: Self.nowSec, zone: zone).takeable)
        let shown = try #require(await group.runner().snapshot())
        try await store.upsertInventory(try PkInventoryItem(compoundId: due.compoundId, unitLabel: "mg", remainingAmount: 900))
        let revision = try await store.journalRevision()
        #expect(original != revision)
        let admission = IntakeCommit.WidgetAdmission(revision: original, generation: 0, isCurrent: { true },
                                                      requestId: "refused", card: shown.takeable?.card)
        await #expect(throws: BiohackStoreError.draftHashMismatch) {
            try await IntakeCommit.$widgetAdmission.withValue(admission) {
                try await IntakeCommit.takeDue(slotKeys: [due.slotKey], shown: [due.slotKey: ShownDose(due)],
                    siteDecisions: [due.scheduleId: .notRecorded], lotDecisions: [due.scheduleId: .notRecorded],
                    store: store, nowMs: Self.nowSec * 1_000, zone: zone)
            }
        }
        await #expect(throws: BiohackStoreError.draftHashMismatch) {
            try await IntakeCommit.$widgetAdmission.withValue(admission) {
                try await DoseSnoozes.start(due.slotKey, tappedAtSec: Self.nowSec, store: store, nowSec: Self.nowSec, zone: zone)
            }
        }
        #expect(await group.runner().take(scheduleId: due.scheduleId, dayIso: dayIso, card: shown.takeable?.card) == nil)
        #expect(await !group.runner().snooze(slot: shown.snoozable?.slot))
        #expect(try await store.journalRevision() == revision)
        #expect(try await store.listAllDoses().isEmpty)
        #expect(try await store.existingCommitReceipt(requestId: "refused", payloadHash: nil) == nil)
        #expect(try await store.getInventory(due.compoundId)?.remainingAmount == 900)
        #expect(try await store.readTwinStateJson(key: "dose_snoozes") == nil)
        try await store.close()
    }

    @Test func aRedeliveredSnoozeCannotMoveItsEndOrRestartAfterExpiry() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let slot = try #require(await group.runner().snapshot()?.snoozable?.slot)
        #expect(await group.runner().snooze(slot: slot))
        let revision = try await group.appStore().journalRevision()
        let later = group.runner(atMs: (Self.nowSec + 600) * 1_000)
        #expect(await later.snooze(slot: slot))
        #expect(await later.snapshot()?.due.first?.snoozedUntilSec == Self.nowSec + 900)
        let expired = group.runner(atMs: (Self.nowSec + 901) * 1_000)
        #expect(await !expired.snooze(slot: slot))
        #expect(try await group.appStore().journalRevision() == revision)
        #expect(await expired.snapshot()?.snoozable?.slot != slot)
    }

    @Test func staleGenerationCorruptionAndRestoreContentionNeverOfferCachedActions() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        let shown = try #require(await group.runner().snapshot())
        do {
            let lock = try GooseStoreFileLock(directory: group.dir, exclusive: true)
            let held = await group.runner().snapshot()
            #expect(held?.takeable == nil && held?.undo == nil && held?.snoozable?.slot == nil)
            #expect(await group.runner().take(scheduleId: "s1", dayIso: dayIso, card: shown.takeable?.card) == nil)
            withExtendedLifetime(lock) {}
        }
        let before = group.defaults.data(forKey: GooseDosePrefs.snapshotKey)
        #expect(prefs.invalidateOffers(isLive: false))
        #expect(await group.runner().snapshot() == nil)
        #expect(group.defaults.data(forKey: GooseDosePrefs.snapshotKey) == before)
        #expect(prefs.invalidateOffers(isLive: true))
        #expect(await group.runner().take(scheduleId: "s1", dayIso: dayIso, card: shown.takeable?.card) == nil)
        #expect(await !group.runner().snooze(slot: shown.snoozable?.slot))
        let fresh = try #require(await group.runner().snapshot()?.takeable)
        let marker = group.dir.appendingPathComponent(".goose-widget-generation")
        let saved = try Data(contentsOf: marker)
        try Data("broken".utf8).write(to: marker)
        #expect(await group.runner().snapshot() == nil)
        try saved.write(to: marker)
        group.defaults.set(Data("broken".utf8), forKey: GooseDosePrefs.snapshotKey)
        #expect(prefs.held(nowSec: Self.nowSec, zone: .timeZone(Self.zone)) == nil)
        let store = try group.appStore()
        try await store.writeTwinStateJson("{", updatedEpochSec: Self.nowSec, schemaVersion: 1, key: "dose_snoozes")
        #expect(await group.runner().take(scheduleId: fresh.scheduleId, dayIso: dayIso, card: fresh.card) == nil)
        #expect(try await store.listAllDoses().isEmpty)
        try await store.close()
    }

    @Test func boundedGlanceRetainsOldPayloadsAndRejectsOversizeOrInvalidState() throws {
        let previous = Data(#"{"bonded":false,"updated":0}"#.utf8)
        let old = try #require(WidgetSnapshot.decode(previous))
        #expect(old.hrSamples == nil)
        var value = WidgetSnapshot(recovery: nil, bpm: 79, batteryPct: nil, bonded: false, updated: old.updated,
                                   hrSamples: Array(UInt8(30)...UInt8(79)))
        #expect(value.hrSamples == Array(UInt8(32)...UInt8(79)))
        let data = try #require(value.payload)
        #expect(data.count <= 1_024 && WidgetSnapshot.decode(data) == value)
        var invalid = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        invalid["hrSamples"] = Array(repeating: 78, count: 49)
        #expect(WidgetSnapshot.decode(try JSONSerialization.data(withJSONObject: invalid)) == nil)
        let exact = data + Data(repeating: 32, count: 1_024 - data.count)
        #expect(WidgetSnapshot.decode(exact) == value)
        #expect(WidgetSnapshot.decode(exact + Data([32])) == nil)
        value.effortDisplay = String(repeating: "é", count: 600)
        #expect(value.payload == nil)
        #expect(WidgetSnapshot.todayURL?.query == nil)
    }
}

extension GooseWidgetContractTests {
    @Test func notificationCanAcquireTheActualExclusiveRestoreLockAfterCommit() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let dir = group.dir
        let prefs = GooseDosePrefs(defaults: group.defaults)
        let published = AsyncStream<Bool>.makeStream()
        let runner = GooseWidgetActionRunner(storeDirectory: dir, prefs: prefs, timeZone: Self.zone,
            nowMs: { Self.nowSec * 1_000 }, notify: {
                let lock = try? GooseStoreFileLock(directory: dir, exclusive: true)
                published.continuation.yield(lock != nil && prefs.snapshot?.undo != nil)
            })
        let card = try #require(await runner.snapshot()?.takeable?.card)
        _ = await runner.take(scheduleId: "s1", dayIso: dayIso, card: card)
        published.continuation.finish()
        var events: [Bool] = []
        for await event in published.stream { events.append(event) }
        #expect(events == [true])
    }

    @Test func oldSingleDoseReceiptRequiresThePublishedSlotAndOperation() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let store = try group.appStore(), zone = PkZone.timeZone(Self.zone)
        let due = try #require(try await DoseDueSlots.resolve(store: store, nowSec: Self.nowSec, zone: zone).takeable)
        let result = try await IntakeCommit.takeDue(slotKeys: [due.slotKey], shown: [due.slotKey: ShownDose(due)],
            store: store, nowMs: Self.nowSec * 1_000, zone: zone)
        guard case .committed(let saved) = result else { Issue.record("Missing earlier Take"); return }
        let receipt = try #require(saved.itemReceipts.first)
        let prefs = GooseDosePrefs(defaults: group.defaults)
        prefs.saveReceipt(prefs.outward(receipt))
        let data = try #require(group.defaults.data(forKey: GooseDosePrefs.receiptKey))
        var fields = try #require(try JSONSerialization.jsonObject(with: data) as? [String: Any])
        #expect(fields["widgetRequestId"] == nil)
        fields["slotKey"] = "sched:wrong:2026-12-02"
        let wrong = String(decoding: try JSONSerialization.data(withJSONObject: fields), as: UTF8.self)
        #expect(await group.runner().undo(receiptPayload: wrong) == nil)
        #expect(prefs.storedReceipt?.doseId == receipt.doseId)
        #expect(try await store.listAllDoses().count == 1)
        #expect(await group.runner().undo(receiptPayload: String(decoding: data, as: UTF8.self)) == .done)
        #expect(try await store.listAllDoses().isEmpty)
        try await store.close()
    }
}

extension GooseWidgetContractTests {
    @Test func expiredTermsOrUnavailableNativeStoresCloseEveryExternalDoor() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        let shown = try #require(await group.runner().snapshot())
        let store = try group.appStore()
        let revision = try await store.journalRevision()
        for reason in ["expired", "missing", "native", "pending", "settled"] {
            let debt = group.dir.appendingPathComponent(reason == "pending" ? GooseStoreFileLock.pendingName : GooseStoreFileLock.settledName)
            switch reason {
            case "expired": group.defaults.set("obsolete", forKey: GooseDosePrefs.consentVersionKey)
            case "missing": group.defaults.removeObject(forKey: GooseDosePrefs.consentVersionKey)
            case "native": try prefs.setNativeAvailable(false)
            default: try FileManager.default.createDirectory(at: debt, withIntermediateDirectories: false)
            }
            #expect(prefs.externalGeneration == nil)
            #expect(prefs.held(nowSec: Self.nowSec, zone: .timeZone(Self.zone)) == nil)
            #expect(await group.runner().snapshot() == nil)
            #expect(await group.runner().take(scheduleId: "s1", dayIso: dayIso, card: shown.takeable?.card) == nil)
            #expect(await !group.runner().snooze(slot: shown.snoozable?.slot))
            await #expect(throws: (any Error).self) {
                try await GooseWidgetActionRunner.projection(store: store, prefs: prefs, nowMs: Self.nowSec * 1_000, timeZone: Self.zone)
            }
            #expect(try await store.journalRevision() == revision)
            #expect(try await store.listAllDoses().isEmpty)
            if reason == "pending" || reason == "settled" { try FileManager.default.removeItem(at: debt) }
            group.defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            try prefs.setNativeAvailable(true)
        }
        let runner = group.runner()
        _ = await runner.take(scheduleId: "s1", dayIso: dayIso, card: shown.takeable?.card)
        let payload = try #require(prefs.snapshot?.undoPayload)
        group.defaults.set("obsolete", forKey: GooseDosePrefs.consentVersionKey)
        #expect(await runner.undo(receiptPayload: payload) == nil)
        #expect(try await store.listAllDoses().count == 1)
        try await store.close()
    }

    private enum Stop: Error { case beforeSQLite }

    /// Simulate termination by leaving the intent immediately before the transaction or
    /// returning directly from the core after commit, bypassing all defaults publication.
    private func interruptedTake(_ group: Group, beforeCommit: Bool = false, revoke: Bool = false) async throws -> IntakeUndoReceipt? {
        let shown = try #require(await group.runner().snapshot()?.takeable)
        let card = try #require(shown.card)
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        let store = try group.appStore()
        let request = WidgetRequest(store: store, nowMs: Self.nowSec * 1_000, timeZone: Self.zone, hidden: false,
            liveGeneration: { prefs.externalGeneration }, token: { prefs.scheduleToken($0) }, beforeTake: {
                try prefs.stageTake($0, card: $1, generation: $2)
                if beforeCommit { throw Stop.beforeSQLite }
                if revoke { prefs.defaults.removeObject(forKey: GooseDosePrefs.consentVersionKey) }
            })
        let command = WidgetCommand(request, action: .take(schedule: shown.scheduleId, day: dayIso, card: card))
        var receipt: IntakeUndoReceipt?
        do {
            if case .take(.committed(let saved), false) = try await GooseCore.applyWidget(command) { receipt = saved }
        } catch Stop.beforeSQLite where beforeCommit {
        } catch BiohackStoreError.draftHashMismatch where revoke {}
        try await store.close()
        #expect(prefs.storedReceipt == nil)
        let bytes = try Data(contentsOf: group.dir.appendingPathComponent(".goose-widget-take"))
        #expect(!String(decoding: bytes, as: UTF8.self).lowercased().contains("caffeine"))
        return receipt
    }

    @Test(arguments: [true, false])
    func interruptedTakeRecoversOnWidgetAndActivityRefreshWithoutRedelivery(activityFirst: Bool) async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let saved = try #require(try await interruptedTake(group))
        for opening in 1...2 {
            let prefs = GooseDosePrefs(defaults: try #require(UserDefaults(suiteName: group.suite)), directory: group.dir)
            prefs.hideCompoundNames = true
            let stamp = saved.committedAtMs + Int64(opening * 1_000)
            if activityFirst {
                let directory = group.dir
                let coordinator = GooseStoreCoordinator(openBiohack: {
                    try SqliteBiohackStore(path: directory.appendingPathComponent(WidgetSnapshot.biohackFileName).path,
                                           zone: .timeZone(Self.zone), clock: { Self.nowSec })
                })
                let read = await coordinator.liveActivityPayload(prefs, nowSec: stamp / 1_000)
                guard case .payload(let payload) = read else { Issue.record("Activity unavailable"); return }
                #expect(payload?.attributes.compoundId == "")
                #expect(prefs.storedReceipt?.widgetRequestId == saved.widgetRequestId)
            }
            let snapshot = try #require(await group.runner(atMs: stamp).snapshot())
            let recovered = try #require(snapshot.undo)
            #expect(recovered.doseId == saved.doseId && recovered.widgetRequestId == saved.widgetRequestId)
            #expect(recovered.undoClosesAtMs == saved.undoClosesAtMs && recovered.compoundId.isEmpty)
            #expect(recovered.creditedStock == 0 && snapshot.undoPayload?.lowercased().contains("caffeine") == false)
            let store = try group.appStore()
            #expect(try await store.listAllDoses().map(\.id) == [saved.doseId])
            #expect(try await store.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 800)
            try await store.close()
        }
        #expect(await group.runner(atMs: saved.undoClosesAtMs).snapshot()?.undo == nil)
    }

    @Test(arguments: [false, true])
    func interruptionOrRevocationBeforeSQLiteNeverPerformsTakeOnRefresh(revoke: Bool) async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        #expect(try await interruptedTake(group, beforeCommit: !revoke, revoke: revoke) == nil)
        group.defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        for _ in 1...2 {
            let snapshot = try #require(await group.runner().snapshot())
            #expect(snapshot.takeable != nil && snapshot.undo == nil)
            let store = try group.appStore()
            #expect(try await store.listAllDoses().isEmpty)
            #expect(try await store.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 1_000)
            try await store.close()
        }
    }

    @Test(arguments: ["expired", "source", "undone", "newer"])
    func interruptedReceiptCannotReviveOrDisplaceAnotherOperation(_ reason: String) async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let saved = try #require(try await interruptedTake(group))
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        var stamp = saved.committedAtMs + 1
        switch reason {
        case "expired": stamp = saved.undoClosesAtMs
        case "source":
            // A prior process retained the old request even after the source changed.
            let path = group.dir.appendingPathComponent(".goose-widget-take")
            let data = try Data(contentsOf: path)
            try prefs.publishGeneration(17)
            try data.write(to: path)
        case "undone":
            let store = try group.appStore()
            let request = try #require(saved.widgetRequestId)
            let operation = try #require(try await store.existingCommitReceipt(requestId: request, payloadHash: nil))
            #expect(try await store.undo(operationId: operation.operationId, nowMs: stamp) == .done)
            try await store.close()
        default:
            prefs.saveReceipt(IntakeUndoReceipt(doseId: "newer", slotKey: "other", scheduleId: "other",
                compoundId: "", compoundName: "", creditedStock: 0, committedAtMs: stamp, widgetRequestId: "newer"))
        }
        for _ in 1...2 {
            let snapshot = try #require(await group.runner(atMs: stamp).snapshot())
            #expect(snapshot.undo?.doseId == (reason == "newer" ? "newer" : nil))
            #expect(prefs.storedReceipt?.doseId == snapshot.undo?.doseId)
        }
    }
}

extension GooseWidgetContractTests {
    @Test func anUnpublishablePendingTakeNeverReachesSQLite() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let shown = try #require(await group.runner().snapshot()?.takeable)
        let store = try group.appStore()
        let revision = try await store.journalRevision()
        let result = await GooseDosePrefs.$excludeFromBackup.withValue({ _ in throw POSIXError(.ENOSPC) }) {
            await group.runner().take(scheduleId: shown.scheduleId, dayIso: dayIso, card: shown.card)
        }
        #expect(result == nil)
        #expect(try await store.journalRevision() == revision)
        #expect(try await store.listAllDoses().isEmpty)
        #expect(try await store.getInventory(PkCompoundCatalog.caffeine.id)?.remainingAmount == 1_000)
        try await store.close()
    }

    @Test func priorActivityCannotReappearAfterReplacementOrExpiredConsent() async throws {
        let group = try Group()
        defer { group.cleanup() }
        try await group.seed()
        let prefs = GooseDosePrefs(defaults: group.defaults, directory: group.dir)
        let start = Date(timeIntervalSince1970: TimeInterval(Self.nowSec))
        var state = GooseDoseActivityAttributes.ContentState(onBoardCurve: Array(repeating: 1, count: 48),
            curveStart: start, curveEnd: start.addingTimeInterval(60), peakCanonical: 0, unitSymbol: "")
        #expect(state.belongsTo(prefs))
        try prefs.publishGeneration(42)
        #expect(!state.belongsTo(prefs))
        state.sourceGeneration = 42
        #expect(state.belongsTo(prefs) && state.isWithinPayloadBudget)
        group.defaults.set("expired", forKey: GooseDosePrefs.consentVersionKey)
        #expect(!state.belongsTo(prefs))
    }
}
