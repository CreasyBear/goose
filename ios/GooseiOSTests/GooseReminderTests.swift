import Foundation
import GooseAppState
import GooseBiohack
import GRDB
import enum StrandCore.GoalPreferences
import UserNotifications
import WhoopStore
import XCTest
@testable import GooseiOS

@MainActor
private final class RecordingNotificationCenter: GooseNotificationCenter {
    var status: UNAuthorizationStatus = .authorized
    var pendingById: [String: UNNotificationRequest] = [:]
    var deliveredIds: Set<String> = []
    var addError: (any Error)?

    func requestAuthorization(options: UNAuthorizationOptions) async throws -> Bool {
        status == .authorized
    }

    func pendingNotificationRequests() async -> [UNNotificationRequest] {
        Array(pendingById.values)
    }

    func authorizationStatus() async -> UNAuthorizationStatus {
        status
    }

    func deliveredNotificationIdentifiers() async -> Set<String> {
        deliveredIds
    }

    func add(_ request: UNNotificationRequest) async throws {
        if let addError { throw addError }
        pendingById[request.identifier] = request
    }

    func removePendingNotificationRequests(withIdentifiers identifiers: [String]) {
        for id in identifiers { pendingById.removeValue(forKey: id) }
    }

    func removeDeliveredNotifications(withIdentifiers identifiers: [String]) {
        for id in identifiers { deliveredIds.remove(id) }
    }
}

final class GooseReminderTests: XCTestCase {
    func testBedtimeUsesElapsedMinutesAndNeverReplaysAPastNudge() {
        XCTAssertEqual(GooseBedtime.reminder(at: 10_000, now: 7_299), 7_300)
        XCTAssertNil(GooseBedtime.reminder(at: 10_000, now: 7_300))
        XCTAssertNil(GooseBedtime.reminder(at: nil, now: 0))
        XCTAssertNil(GooseBedtime.reminder(at: .min, now: 0))
    }

    @MainActor
    private func withLiveReminderSession(
        now: Date,
        zone: TimeZone,
        _ body: @MainActor (GooseAppModel, SqliteBiohackStore, UserDefaults, RecordingNotificationCenter, GooseDoseReminders) async throws -> Void
    ) async throws {
        let files = try GooseBackupExportTests.Scratch()
        let suite = "goose.tests.reminders.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        let previousPages = GoalPreferences.standard
        let previousFiles = GooseInSample.files
        defer {
            if GoalPreferences.standard === defaults { GoalPreferences.standard = previousPages }
            if GooseInSample.files == .folder(files.root) { GooseInSample.files = previousFiles }
            defaults.removePersistentDomain(forName: suite)
        }
        let seconds = Int64(now.timeIntervalSince1970)
        let ledger = GooseOffloadLedger { files.root.appendingPathComponent("revision.json") }
        let store = GooseStoreCoordinator(
            whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: files.corePath, clockNowMs: { seconds * 1_000 }) },
            openBiohack: {
                try SqliteBiohackStore(path: files.journalPath, zone: .timeZone(zone), clock: { seconds },
                                       observesSuspensionNotifications: false)
            },
            offloadLedger: ledger,
            admission: GooseWriterAdmission(),
            revisions: GooseStoreRevisions(),
            sessionClock: .fixed(instant: now, zone: zone),
            chosenWakeMinute: { GooseWristAlarm.chosenWakeMinute(in: defaults) }
        )
        let analysis = GooseAnalysisRunner(store: store, ledger: ledger, body: {
            GooseBody.entered([defaults], sample: store.sessionClock.snapshot())
        })
        let model = GooseAppModel(
            arguments: ["Goose"], defaults: defaults, store: store,
            liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
            readHealth: { .notRequested }, requestHealth: { .notRequested }, analysis: analysis,
            backupStagingRoot: files.staging, ownPages: defaults, ownFiles: .folder(files.root),
            sampleRoot: files.root.appendingPathComponent("sample", isDirectory: true)
        )
        func close() async throws {
            model.exitSample()
            await model.settle()
            await model.settlePresence()
            await model.launchSweep?.value
            await analysis.settle()
            try await store.closeForGood()
        }
        do {
            await model.start()
            await model.settlePresence()
            model.acceptConsent()
            model.completeOnboarding()
            await model.settle()
            XCTAssertTrue(GooseDoseReminders.live(model))
            let journal = try await store.withJournal { journal, _ in journal }
            let center = RecordingNotificationCenter()
            let reminders = GooseDoseReminders(defaults: defaults, center: center)
            try await body(model, journal, defaults, center, reminders)
        } catch {
            try await close()
            throw error
        }
        try await close()
    }

    @MainActor
    func testMultiDayDoseAndBedtimeRemindersScheduleAcrossDaysRedactNamesAndRemoveTakenSlots() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        // 2026-12-30 22:30+08:00: after today's 08:00 dose and after tonight's 22:15 wind-down for 23:00 bedtime.
        let nowSec: Int64 = 1_798_641_000
        let now = Date(timeIntervalSince1970: TimeInterval(nowSec))

        try await withLiveReminderSession(now: now, zone: perth) { model, journal, defaults, center, reminders in
            defaults.set(true, forKey: GooseDoseReminders.Kind.dose.key)
            defaults.set(true, forKey: GooseDoseReminders.Kind.bedtime.key)
            defaults.set(7 * 60, forKey: "goose.sleepPlanner.wakeMinutes")
            defaults.set(true, forKey: GooseDosePrefs.hideCompoundNamesKey)

            let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)
            XCTAssertEqual(today.description, "2026-12-30")
            let tomorrow = today.plusDays(1)
            let dayTwo = today.plusDays(2)

            try await journal.upsertSchedule(try DoseSchedule(
                id: "morning_caf",
                compoundId: "caffeine",
                startEpochSec: nowSec - 3 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24,
                                      durationDays: 60, targetLocalMin: 8 * 60)],
                startDayIso: today.plusDays(-2).description
            ))
            try await journal.upsertSchedule(try DoseSchedule(
                id: "weekly_sema",
                compoundId: "semaglutide_sc",
                startEpochSec: nowSec,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(0.25, .mg), intervalHours: 168,
                                      durationDays: 60, route: .subcutaneous, targetLocalMin: 9 * 60)],
                route: .subcutaneous,
                startDayIso: tomorrow.description
            ))

            // Explicit logged bedtime on day +2 at 22:30 local -> reminder 45 min earlier at 21:45 local.
            let dayTwoBedSec = DoseDueSlots.instant(ofLocalSecond: (22 * 60 + 30) * 60, onDay: dayTwo, zone: pkZone)
            try await journal.saveMetabolicLog(MetabolicDayLog(date: dayTwo.description, bedtimeEpochSec: dayTwoBedSec))

            await reminders.reconcileNow(model)

            let tomorrowCafAt = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: tomorrow, zone: pkZone)
            let tomorrowCafId = GooseDoseReminders.requestIdentifier(.dose, "sched:morning_caf:\(tomorrow.description)|\(tomorrowCafAt)")
            let tomorrowSemaAt = DoseDueSlots.instant(ofLocalSecond: 9 * 3_600, onDay: tomorrow, zone: pkZone)
            let tomorrowSemaId = GooseDoseReminders.requestIdentifier(.dose, "sched:weekly_sema:\(tomorrow.description)|\(tomorrowSemaAt)")

            let cafReq = try XCTUnwrap(center.pendingById[tomorrowCafId], "Tomorrow morning's 08:00 dose must be scheduled overnight")
            let cafTrigger = try XCTUnwrap(cafReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(cafTrigger.timeInterval, TimeInterval(tomorrowCafAt - nowSec), accuracy: 1.0)
            XCTAssertEqual(cafReq.content.title, "Goose")
            XCTAssertEqual(cafReq.content.body, "A dose is due")

            let semaReq = try XCTUnwrap(center.pendingById[tomorrowSemaId], "Tomorrow's weekly 09:00 dose must be scheduled once")
            let semaTrigger = try XCTUnwrap(semaReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(semaTrigger.timeInterval, TimeInterval(tomorrowSemaAt - nowSec), accuracy: 1.0)

            // Every upcoming day in the 7-day window (days +1..+6) has its 08:00 caffeine reminder and evening bedtime reminder.
            for offset in Int64(1)..<GooseDoseReminders.horizonDays {
                let futureDay = today.plusDays(offset)
                let doseAt = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: futureDay, zone: pkZone)
                let doseId = GooseDoseReminders.requestIdentifier(.dose, "sched:morning_caf:\(futureDay.description)|\(doseAt)")
                XCTAssertNotNil(center.pendingById[doseId], "Missing scheduled dose reminder on \(futureDay.description)")
            }

            // Tonight's 22:15 bedtime nudge already passed at 22:30, while tomorrow's 22:15 and day +2's 21:45 are scheduled.
            let tomorrowBedAt = DoseDueSlots.instant(ofLocalSecond: 23 * 3_600, onDay: tomorrow, zone: pkZone) - 2_700
            let tomorrowBedId = GooseDoseReminders.requestIdentifier(.bedtime, String(tomorrowBedAt))
            let dayTwoBedReminderAt = dayTwoBedSec - 2_700
            let dayTwoBedId = GooseDoseReminders.requestIdentifier(.bedtime, String(dayTwoBedReminderAt))
            let bedReq = try XCTUnwrap(center.pendingById[tomorrowBedId], "Tomorrow's bedtime wind-down must be scheduled")
            XCTAssertEqual(bedReq.content.body, "Time to wind down")
            XCTAssertNotNil(center.pendingById[dayTwoBedId], "Explicit future logged bedtime reminder must be scheduled")

            let bedtimeRequests = center.pendingById.values.filter { $0.identifier.hasPrefix("goose.alerts.bedtime.") }
            XCTAssertEqual(bedtimeRequests.count, 6)

            // Names Hidden privacy redaction: zero compound names, amounts, or schedule ids anywhere in pending requests.
            for request in center.pendingById.values {
                let combined = "\(request.identifier) \(request.content.title) \(request.content.body) \(request.content.userInfo)"
                for secret in ["caffeine", "semaglutide", "200", "0.25", "morning_caf", "weekly_sema"] {
                    XCTAssertFalse(combined.localizedCaseInsensitiveContains(secret), "Leaked \(secret) in \(combined)")
                }
            }

            // Taking tomorrow's weekly dose early (within its 12h early window) and skipping tomorrow's 08:00 daily slot removes both on refresh.
            let state = try await DoseDueSlots.resolve(store: journal, nowSec: nowSec, zone: pkZone)
            let dueWeekly = try XCTUnwrap(state.due.first(where: { $0.slotKey == "sched:weekly_sema:\(tomorrow.description)" }))
            let takeResult = try await IntakeCommit.takeDue(
                slotKeys: [dueWeekly.slotKey],
                shown: [dueWeekly.slotKey: ShownDose(dueWeekly)],
                store: journal,
                nowMs: nowSec * 1_000,
                zone: pkZone
            )
            guard case .committed = takeResult else {
                XCTFail("Expected early weekly dose take to commit, got \(takeResult)")
                return
            }
            try await journal.suppressExternalRef(
                "sched:morning_caf:\(tomorrow.description)",
                reason: BiohackStoreConstants.suppressionReasonSlotSkipped,
                suppressedAtEpochSec: nowSec
            )
            await reminders.reconcileNow(model)

            XCTAssertNil(center.pendingById[tomorrowSemaId], "Early-taken weekly slot must be cancelled on refresh")
            XCTAssertNil(center.pendingById[tomorrowCafId], "Skipped next-day slot must be cancelled on refresh")

            let dayTwoCafAt = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: dayTwo, zone: pkZone)
            let dayTwoCafId = GooseDoseReminders.requestIdentifier(.dose, "sched:morning_caf:\(dayTwo.description)|\(dayTwoCafAt)")
            XCTAssertNotNil(center.pendingById[dayTwoCafId], "Later untaken days must remain scheduled")
        }
    }

    @MainActor
    func testDenseMultiDayStackStaysStrictlyBelowNotificationCeilingWithoutStarvingBedtime() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        // 2026-12-30 07:00+08:00: all 10 daily schedules (08:00..17:00) and tonight's bedtime are still ahead across all 7 days (77 candidates).
        let nowSec: Int64 = 1_798_585_200
        let now = Date(timeIntervalSince1970: TimeInterval(nowSec))

        try await withLiveReminderSession(now: now, zone: perth) { model, journal, defaults, center, reminders in
            defaults.set(true, forKey: GooseDoseReminders.Kind.dose.key)
            defaults.set(true, forKey: GooseDoseReminders.Kind.bedtime.key)
            defaults.set(7 * 60, forKey: "goose.sleepPlanner.wakeMinutes")

            let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)
            for idx in 0..<10 {
                try await journal.upsertSchedule(try DoseSchedule(
                    id: "stack_\(idx)",
                    compoundId: "caffeine",
                    startEpochSec: nowSec - 86_400,
                    steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(50, .mg), intervalHours: 24,
                                          durationDays: 60, targetLocalMin: (8 + idx) * 60)],
                    startDayIso: today.description
                ))
            }

            await reminders.reconcileNow(model)

            XCTAssertLessThanOrEqual(center.pendingById.count, GooseDoseReminders.maxPendingNotifications)
            XCTAssertLessThan(center.pendingById.count, 64, "Pending notifications must stay strictly below iOS's 64-request ceiling")

            let dosePending = center.pendingById.values.filter { $0.identifier.hasPrefix("goose.alerts.dose.") }
            let bedtimePending = center.pendingById.values.filter { $0.identifier.hasPrefix("goose.alerts.bedtime.") }
            XCTAssertEqual(dosePending.count, GooseDoseReminders.maxDoseNotifications)
            XCTAssertEqual(bedtimePending.count, GooseDoseReminders.maxBedtimeNotifications)

            // Verify the soonest slots (today and tomorrow) won over distant day +6 slots.
            let tomorrowFirstAt = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: today.plusDays(1), zone: pkZone)
            let tomorrowFirstId = GooseDoseReminders.requestIdentifier(.dose, "sched:stack_0:\(today.plusDays(1).description)|\(tomorrowFirstAt)")
            XCTAssertNotNil(center.pendingById[tomorrowFirstId])

            let daySixLastAt = DoseDueSlots.instant(ofLocalSecond: 17 * 3_600, onDay: today.plusDays(6), zone: pkZone)
            let daySixLastId = GooseDoseReminders.requestIdentifier(.dose, "sched:stack_9:\(today.plusDays(6).description)|\(daySixLastAt)")
            XCTAssertNil(center.pendingById[daySixLastId])
        }
    }

    // MARK: - Gate-2 Blocker #6: Terminated-Host Widget Snooze / Take / Undo Notification Reconciliation

    @MainActor
    func testWidgetSnoozeTakeAndUndoWithTerminatedHostReconcileOpaqueNotificationsDirectly() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        // 2026-12-30 08:05+08:00: 08:00 daily dose is due now (its original alert already fired).
        let nowSec: Int64 = 1_798_589_100
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)
        let tomorrow = today.plusDays(1)
        let dueAtSec = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: today, zone: pkZone)

        let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-widget-remind-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        let suite = "goose.tests.widget.reminders.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: dir)
        }

        defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        defaults.set(true, forKey: GooseReminderKind.dose.key)
        let prefs = GooseDosePrefs(defaults: defaults, directory: dir)
        try prefs.setNativeAvailable(true)
        prefs.hideCompoundNames = true

        let dbPath = dir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
        let seedStore = try SqliteBiohackStore(path: dbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
        try await seedStore.upsertSchedule(try DoseSchedule(
            id: "sched_bpc",
            compoundId: "bpc_157",
            startEpochSec: nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(250, .mcg), intervalHours: 24,
                                  durationDays: 60, route: .subcutaneous, targetLocalMin: 8 * 60)],
            route: .subcutaneous,
            startDayIso: today.plusDays(-2).description
        ))
        try await seedStore.close()

        // No GooseHost / GooseAppModel / GooseDoseReminders is running.
        // Simulate that the original 08:00 alert already fired and an obsolete stale alert still sits in pending.
        let center = RecordingNotificationCenter()
        let originalSlotKey = "sched:sched_bpc:\(today.description)"
        let originalAlertId = GooseNotificationReconciler.requestIdentifier(.dose, "\(originalSlotKey)|\(dueAtSec)")
        let obsoleteAlertId = GooseNotificationReconciler.requestIdentifier(.dose, "sched:stale_old:2026-12-29|1798500000")
        center.deliveredIds.insert(originalAlertId)
        let obsoleteContent = UNMutableNotificationContent()
        obsoleteContent.title = "Goose"
        obsoleteContent.body = "A dose is due"
        center.pendingById[obsoleteAlertId] = UNNotificationRequest(identifier: obsoleteAlertId, content: obsoleteContent, trigger: nil)

        let runner = GooseWidgetActionRunner(
            storeDirectory: dir,
            prefs: prefs,
            timeZone: perth,
            nowMs: { nowSec * 1_000 },
            notify: {},
            notificationCenter: center
        )

        // 1. Widget Snooze with Names Hidden = true and NO running host schedules the replacement alert at snooze expiry.
        let initialSnapshotRaw = await runner.snapshot()
        let initialSnapshot = try XCTUnwrap(initialSnapshotRaw)
        XCTAssertTrue(initialSnapshot.hideCompoundNames)
        let snoozeSlot = try XCTUnwrap(initialSnapshot.snoozable?.slot)
        let snoozeOutcome = await SnoozeDoseIntent(slot: snoozeSlot).execute(using: runner)
        XCTAssertTrue(snoozeOutcome.snoozed)
        XCTAssertNil(snoozeOutcome.notice)

        let snoozedUntilSec = nowSec + DoseSnoozes.lastsSec
        let replacementId = GooseNotificationReconciler.requestIdentifier(.dose, "\(originalSlotKey)|\(snoozedUntilSec)")
        let replacementReq = try XCTUnwrap(
            center.pendingById[replacementId],
            "Widget Snooze with terminated host must schedule a replacement UNNotificationRequest at snooze expiry"
        )
        let replacementTrigger = try XCTUnwrap(replacementReq.trigger as? UNTimeIntervalNotificationTrigger)
        XCTAssertEqual(replacementTrigger.timeInterval, TimeInterval(DoseSnoozes.lastsSec), accuracy: 1.0)
        XCTAssertEqual(replacementReq.content.title, "Goose")
        XCTAssertEqual(replacementReq.content.body, "A dose is due")
        XCTAssertTrue(replacementReq.content.userInfo.isEmpty)
        XCTAssertNil(center.pendingById[obsoleteAlertId], "Obsolete dose notification must be cleared on widget Snooze")

        // Tomorrow's upcoming dose is also scheduled and total pending stays strictly below the iOS 64-request ceiling.
        let tomorrowDueAt = DoseDueSlots.instant(ofLocalSecond: 8 * 3_600, onDay: tomorrow, zone: pkZone)
        let tomorrowId = GooseNotificationReconciler.requestIdentifier(.dose, "sched:sched_bpc:\(tomorrow.description)|\(tomorrowDueAt)")
        XCTAssertNotNil(center.pendingById[tomorrowId])
        XCTAssertLessThanOrEqual(center.pendingById.count, GooseNotificationReconciler.maxPendingNotifications)
        XCTAssertLessThan(center.pendingById.count, 64)

        // Names Hidden redaction: zero compound names, amounts, or schedule ids anywhere in pending requests.
        for request in center.pendingById.values {
            let combined = "\(request.identifier) \(request.content.title) \(request.content.body) \(request.content.userInfo)"
            for secret in ["bpc", "250", "sched_bpc", "subcutaneous"] {
                XCTAssertFalse(combined.localizedCaseInsensitiveContains(secret), "Leaked \(secret) in \(combined)")
            }
        }

        // 2. Widget Take with NO running host cancels today's due/snoozed reminder while keeping tomorrow's reminder.
        let takeDir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-widget-take-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: takeDir, withIntermediateDirectories: true)
        let takeSuite = "goose.tests.widget.take.\(UUID().uuidString)"
        let takeDefaults = try XCTUnwrap(UserDefaults(suiteName: takeSuite))
        defer {
            takeDefaults.removePersistentDomain(forName: takeSuite)
            try? FileManager.default.removeItem(at: takeDir)
        }
        takeDefaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        takeDefaults.set(true, forKey: GooseReminderKind.dose.key)
        let takePrefs = GooseDosePrefs(defaults: takeDefaults, directory: takeDir)
        try takePrefs.setNativeAvailable(true)
        takePrefs.hideCompoundNames = false

        let takeDbPath = takeDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
        let takeSeed = try SqliteBiohackStore(path: takeDbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
        try await takeSeed.upsertSchedule(try DoseSchedule(
            id: "sched_caf",
            compoundId: "caffeine",
            startEpochSec: nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24,
                                  durationDays: 60, targetLocalMin: 8 * 60)],
            startDayIso: today.plusDays(-2).description
        ))
        try await takeSeed.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 2_000))
        try await takeSeed.close()

        let takeCenter = RecordingNotificationCenter()
        let takeRunner = GooseWidgetActionRunner(
            storeDirectory: takeDir,
            prefs: takePrefs,
            timeZone: perth,
            nowMs: { nowSec * 1_000 },
            notify: {},
            notificationCenter: takeCenter
        )

        // First snooze so today has a pending future snooze request at +15 min, then Take it from the widget.
        let beforeTakeSnapRaw = await takeRunner.snapshot()
        let beforeTakeSnap = try XCTUnwrap(beforeTakeSnapRaw)
        let cafSnoozeSlot = try XCTUnwrap(beforeTakeSnap.snoozable?.slot)
        let cafSnooze = await SnoozeDoseIntent(slot: cafSnoozeSlot).execute(using: takeRunner)
        XCTAssertTrue(cafSnooze.snoozed)
        let cafSlotKey = "sched:sched_caf:\(today.description)"
        let cafSnoozeId = GooseNotificationReconciler.requestIdentifier(.dose, "\(cafSlotKey)|\(snoozedUntilSec)")
        XCTAssertNotNil(takeCenter.pendingById[cafSnoozeId])

        let afterSnoozeSnapRaw = await takeRunner.snapshot()
        let afterSnoozeSnap = try XCTUnwrap(afterSnoozeSnapRaw)
        let takeable = try XCTUnwrap(afterSnoozeSnap.takeable)
        let takeCard = try XCTUnwrap(takeable.card)
        let takeOutcome = await TakeDoseIntent(scheduleId: takeable.scheduleId, dayIso: today.description, card: takeCard)
            .execute(using: takeRunner)
        guard case .committed? = takeOutcome.result else {
            XCTFail("Expected widget Take to commit, got \(String(describing: takeOutcome.result))")
            return
        }
        XCTAssertNil(takeOutcome.notice)
        XCTAssertNil(takeCenter.pendingById[cafSnoozeId], "Widget Take must cancel the pending reminder for the taken slot")
        let tomorrowCafId = GooseNotificationReconciler.requestIdentifier(.dose, "sched:sched_caf:\(tomorrow.description)|\(tomorrowDueAt)")
        XCTAssertNotNil(takeCenter.pendingById[tomorrowCafId], "Tomorrow's untaken dose reminder must stay scheduled")

        // 3. Widget Undo with NO running host restores the un-taken slot and re-schedules its due reminder cleanly.
        // Taking a dose ends its snooze (`SqliteBiohackStore.endSnoozes`), so Undo restores the slot at its `dueAtSec`.
        let afterTakeSnapRaw = await takeRunner.snapshot()
        let afterTakeSnap = try XCTUnwrap(afterTakeSnapRaw)
        let undoPayload = try XCTUnwrap(afterTakeSnap.undoPayload)
        let undoOutcome = await UndoDoseIntent(receiptPayload: undoPayload).execute(using: takeRunner)
        XCTAssertEqual(undoOutcome.answer, .done)
        XCTAssertNil(undoOutcome.notice)
        let cafDueId = GooseNotificationReconciler.requestIdentifier(.dose, "\(cafSlotKey)|\(dueAtSec)")
        XCTAssertNil(takeCenter.pendingById[cafSnoozeId], "Ended snooze must not reappear after Take + Undo")
        let restoredReq = try XCTUnwrap(
            takeCenter.pendingById[cafDueId],
            "Widget Undo must restore the pending reminder for the un-taken slot"
        )
        XCTAssertEqual(restoredReq.content.title, "Goose")
        XCTAssertEqual(restoredReq.content.body, "A dose is due")
        XCTAssertTrue(restoredReq.content.userInfo.isEmpty)
    }

    @MainActor
    func testWidgetSnoozeSurfacesReminderFailureWhenDeniedOrAddThrowsAndPreservesPriorPendingOnReadFailure() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        let nowSec: Int64 = 1_798_589_100
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)

        func makeRunnerHarness(center: RecordingNotificationCenter) async throws -> (
            dir: URL, suite: String, prefs: GooseDosePrefs, runner: GooseWidgetActionRunner
        ) {
            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-widget-fail-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let suite = "goose.tests.widget.fail.\(UUID().uuidString)"
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            defaults.set(true, forKey: GooseReminderKind.dose.key)
            let prefs = GooseDosePrefs(defaults: defaults, directory: dir)
            try prefs.setNativeAvailable(true)
            let dbPath = dir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
            let store = try SqliteBiohackStore(path: dbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
            try await store.upsertSchedule(try DoseSchedule(
                id: "sched_fail_test",
                compoundId: "caffeine",
                startEpochSec: nowSec - 2 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24,
                                      durationDays: 60, targetLocalMin: 8 * 60)],
                startDayIso: today.plusDays(-2).description
            ))
            try await store.close()
            let runner = GooseWidgetActionRunner(
                storeDirectory: dir,
                prefs: prefs,
                timeZone: perth,
                nowMs: { nowSec * 1_000 },
                notify: {},
                notificationCenter: center
            )
            return (dir, suite, prefs, runner)
        }

        // Subcase 1: Notification authorization denied -> surfaces plain wearer-facing notice on widget snapshot.
        do {
            let deniedCenter = RecordingNotificationCenter()
            deniedCenter.status = .denied
            let harness = try await makeRunnerHarness(center: deniedCenter)
            defer {
                UserDefaults.standard.removePersistentDomain(forName: harness.suite)
                try? FileManager.default.removeItem(at: harness.dir)
            }
            let snapRaw = await harness.runner.snapshot()
            let snap = try XCTUnwrap(snapRaw)
            let slot = try XCTUnwrap(snap.snoozable?.slot)
            let outcome = await SnoozeDoseIntent(slot: slot).execute(using: harness.runner)
            XCTAssertTrue(outcome.snoozed)
            XCTAssertEqual(outcome.notice, .snoozeReminderUnavailable)
            XCTAssertEqual(harness.prefs.snapshot?.notice?.notice, .snoozeReminderUnavailable)
            let noticeText = try XCTUnwrap(outcome.notice?.text).lowercased()
            XCTAssertTrue(noticeText.contains("notifications are off"))
            XCTAssertFalse(noticeText.contains("caffeine"))
        }

        // Subcase 2: UNUserNotificationCenter.add throws -> surfaces plain wearer-facing scheduling failure notice.
        do {
            let failingCenter = RecordingNotificationCenter()
            failingCenter.status = .authorized
            failingCenter.addError = CocoaError(.fileWriteUnknown)
            let harness = try await makeRunnerHarness(center: failingCenter)
            defer {
                UserDefaults.standard.removePersistentDomain(forName: harness.suite)
                try? FileManager.default.removeItem(at: harness.dir)
            }
            let snapRaw = await harness.runner.snapshot()
            let snap = try XCTUnwrap(snapRaw)
            let slot = try XCTUnwrap(snap.snoozable?.slot)
            let outcome = await SnoozeDoseIntent(slot: slot).execute(using: harness.runner)
            XCTAssertTrue(outcome.snoozed)
            XCTAssertEqual(outcome.notice, .snoozeReminderFailed)
            XCTAssertEqual(harness.prefs.snapshot?.notice?.notice, .snoozeReminderFailed)
        }

        // Subcase 3: SQLite read failure during reconciliation preserves all prior pending notifications untouched.
        do {
            let center = RecordingNotificationCenter()
            let existingId = GooseNotificationReconciler.requestIdentifier(.dose, "sched:existing:2026-12-30|1798600000")
            let content = UNMutableNotificationContent()
            content.title = "Goose"
            content.body = "A dose is due"
            center.pendingById[existingId] = UNNotificationRequest(identifier: existingId, content: content, trigger: nil)

            let dir = FileManager.default.temporaryDirectory.appendingPathComponent("goose-read-fail-\(UUID().uuidString)", isDirectory: true)
            try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            let suite = "goose.tests.readfail.\(UUID().uuidString)"
            let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
            defer {
                defaults.removePersistentDomain(forName: suite)
                try? FileManager.default.removeItem(at: dir)
            }
            defaults.set(true, forKey: GooseReminderKind.dose.key)
            let dbPath = dir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
            let store = try SqliteBiohackStore(path: dbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
            // Drop the schedules table underneath the open store to trigger a genuine SQLite read failure.
            let rawQueue = try DatabaseQueue(path: dbPath)
            try await rawQueue.write { db in
                try db.execute(sql: "DROP TABLE pk_dose_schedules")
            }
            try rawQueue.close()

            let readOutcome = await GooseNotificationReconciler.reconcileFromStore(
                store,
                defaults: GooseSendableDefaults(defaults),
                nowSec: nowSec,
                zone: pkZone,
                center: center
            )
            try await store.close()
            XCTAssertEqual(readOutcome, .readFailed)
            XCTAssertNotNil(center.pendingById[existingId], "Prior pending notification must be preserved when SQLite read fails")
        }
    }

    // MARK: - Phase 4 Blocker R3: Post-Commit Marker Failure Honesty & Legacy Snooze Write-Intent Guard

    private final class SendableCounter: @unchecked Sendable {
        private let lock = NSLock()
        private var storage = 0

        func increment() {
            lock.withLock { storage += 1 }
        }

        var value: Int {
            lock.withLock { storage }
        }
    }

    @MainActor
    func testWidgetPostCommitMarkerFailurePreservesCommittedTakeUndoSnoozeAndNeverReportsNothingLogged() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        // 2026-12-30 08:05+08:00: 08:00 daily dose is due now.
        let nowSec: Int64 = 1_798_589_100
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)

        let root = FileManager.default.temporaryDirectory.appendingPathComponent("goose-r3-postcommit-\(UUID().uuidString)", isDirectory: true)
        let groupDir = root.appendingPathComponent("group", isDirectory: true)
        let privateDir = root.appendingPathComponent("private", isDirectory: true)
        try FileManager.default.createDirectory(at: groupDir, withIntermediateDirectories: true)
        try FileManager.default.createDirectory(at: privateDir, withIntermediateDirectories: true)
        let suite = "goose.tests.r3.postcommit.\(UUID().uuidString)"
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer {
            defaults.removePersistentDomain(forName: suite)
            try? FileManager.default.removeItem(at: root)
        }

        let groupId = "group.io.github.creasybear.goose.R3TEST"
        defaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
        defaults.set(true, forKey: GooseReminderKind.dose.key)
        let prefs = GooseDosePrefs(defaults: defaults, directory: groupDir)
        try prefs.setNativeAvailable(true)
        prefs.hideCompoundNames = false

        let dbPath = groupDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
        let seedStore = try SqliteBiohackStore(path: dbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
        try await seedStore.upsertSchedule(try DoseSchedule(
            id: "sched_r3_caf",
            compoundId: "caffeine",
            startEpochSec: nowSec - 2 * 86_400,
            steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(200, .mg), intervalHours: 24,
                                  durationDays: 60, targetLocalMin: 8 * 60)],
            startDayIso: today.plusDays(-2).description
        ))
        try await seedStore.upsertInventory(try PkInventoryItem(compoundId: "caffeine", unitLabel: "mg", remainingAmount: 2_000))
        try await seedStore.close()

        try JournalContainerMarker(
            containerKind: .appGroup,
            groupId: groupId,
            populated: true,
            writeIntentPending: false
        ).write(to: privateDir)

        let center = RecordingNotificationCenter()
        let notifyCounter = SendableCounter()
        let runner = GooseWidgetActionRunner(
            storeDirectory: groupDir,
            prefs: prefs,
            timeZone: perth,
            nowMs: { nowSec * 1_000 },
            notify: { notifyCounter.increment() },
            notificationCenter: center,
            privateDirectory: privateDir,
            groupId: groupId
        )

        func readWidgetIntent() throws -> JournalContainerMarker.WidgetWriteIntent {
            let url = groupDir.appendingPathComponent(JournalContainerMarker.widgetWriteIntentFileName)
            let data = try Data(contentsOf: url)
            return try JSONDecoder().decode(JournalContainerMarker.WidgetWriteIntent.self, from: data)
        }

        // 1. Take commits durably, then the SECOND marker write (`.widgetIntentPostCommit`) fails.
        let beforeTakeSnapRaw = await runner.snapshot()
        let beforeTakeSnap = try XCTUnwrap(beforeTakeSnapRaw)
        let takeable = try XCTUnwrap(beforeTakeSnap.takeable)
        let takeCard = try XCTUnwrap(takeable.card)

        let takeOutcome = await JournalContainerMarker.$writeFault.withValue({ phase in
            if phase == .widgetIntentPostCommit { throw POSIXError(.EIO) }
        }) {
            await TakeDoseIntent(scheduleId: takeable.scheduleId, dayIso: today.description, card: takeCard)
                .execute(using: runner)
        }

        guard case .committed(let committedReceipt)? = takeOutcome.result else {
            XCTFail("Expected committed Take result even when post-commit marker write fails, got \(String(describing: takeOutcome.result))")
            return
        }
        XCTAssertEqual(takeOutcome.notice, .savedNeedsSync)
        let takeNoticeText = try XCTUnwrap(takeOutcome.notice?.text)
        XCTAssertFalse(takeNoticeText.localizedCaseInsensitiveContains("Nothing was logged"), "Must never tell wearer Nothing was logged after commit: \(takeNoticeText)")
        XCTAssertTrue(takeNoticeText.localizedCaseInsensitiveContains("Logged"))
        XCTAssertEqual(notifyCounter.value, 1, "Darwin host ping must still fire after committed Take")
        XCTAssertNotNil(prefs.storedReceipt, "Undo receipt must be preserved in prefs after post-commit marker failure")
        let afterTakeSnap = try XCTUnwrap(prefs.snapshot)
        XCTAssertEqual(afterTakeSnap.notice?.notice, .savedNeedsSync)
        let preservedUndoPayload = try XCTUnwrap(afterTakeSnap.undoPayload, "Undo must stay preserved on widget snapshot")

        // Verify exact single committed dose in SQLite (zero duplicates) and retained recovery markers.
        do {
            let verifyStore = try SqliteBiohackStore(readOnlyPath: dbPath, zone: pkZone, clock: { nowSec })
            let doses = try await verifyStore.listAllDoses()
            try await verifyStore.close()
            XCTAssertEqual(doses.map(\.id), [committedReceipt.doseId])
            XCTAssertEqual(doses.first?.doseAmount, 200)
        }
        XCTAssertFalse(try readWidgetIntent().committed, "Widget recovery intent must remain committed == false on post-commit write failure")
        XCTAssertEqual(try JournalContainerMarker.read(in: privateDir)?.writeIntentPending, true, "Private writeIntentPending must stay true for host recovery")

        // 2. Undo commits durably using the preserved Undo token, then the SECOND marker write (`.appGroupMarkerReconcile`) fails.
        let undoOutcome = await JournalContainerMarker.$writeFault.withValue({ phase in
            if phase == .appGroupMarkerReconcile { throw POSIXError(.EIO) }
        }) {
            await UndoDoseIntent(receiptPayload: preservedUndoPayload).execute(using: runner)
        }

        XCTAssertEqual(undoOutcome.answer, .done)
        XCTAssertEqual(undoOutcome.notice, .undoneNeedsSync)
        let undoNoticeText = try XCTUnwrap(undoOutcome.notice?.text)
        XCTAssertFalse(undoNoticeText.localizedCaseInsensitiveContains("Not undone"))
        XCTAssertTrue(undoNoticeText.localizedCaseInsensitiveContains("Undone"))
        XCTAssertEqual(notifyCounter.value, 2, "Darwin host ping must still fire after committed Undo")
        XCTAssertEqual(prefs.snapshot?.notice?.notice, .undoneNeedsSync)

        do {
            let verifyStore = try SqliteBiohackStore(readOnlyPath: dbPath, zone: pkZone, clock: { nowSec })
            let doses = try await verifyStore.listAllDoses()
            try await verifyStore.close()
            XCTAssertTrue(doses.isEmpty, "Undo must remove the single committed dose cleanly")
        }
        XCTAssertEqual(try JournalContainerMarker.read(in: privateDir)?.writeIntentPending, true, "Private writeIntentPending must stay true after post-commit reconcile failure")

        // 3. Snooze commits durably, then the SECOND marker write (`.widgetIntentPostCommit`) fails.
        let beforeSnoozeSnapRaw = await runner.snapshot()
        let beforeSnoozeSnap = try XCTUnwrap(beforeSnoozeSnapRaw)
        let snoozeSlot = try XCTUnwrap(beforeSnoozeSnap.snoozable?.slot)

        let snoozeOutcome = await JournalContainerMarker.$writeFault.withValue({ phase in
            if phase == .widgetIntentPostCommit { throw POSIXError(.EIO) }
        }) {
            await SnoozeDoseIntent(slot: snoozeSlot).execute(using: runner)
        }

        XCTAssertTrue(snoozeOutcome.snoozed, "Committed Snooze must return true even when post-commit marker write fails")
        XCTAssertEqual(snoozeOutcome.notice, .snoozedNeedsSync)
        let snoozeNoticeText = try XCTUnwrap(snoozeOutcome.notice?.text)
        XCTAssertFalse(snoozeNoticeText.localizedCaseInsensitiveContains("Not snoozed"))
        XCTAssertTrue(snoozeNoticeText.localizedCaseInsensitiveContains("Snoozed"))
        XCTAssertEqual(notifyCounter.value, 3, "Darwin host ping must still fire after committed Snooze")
        XCTAssertEqual(prefs.snapshot?.notice?.notice, .snoozedNeedsSync)
        XCTAssertFalse(try readWidgetIntent().committed)
        XCTAssertEqual(try JournalContainerMarker.read(in: privateDir)?.writeIntentPending, true)

        do {
            let verifyStore = try SqliteBiohackStore(readOnlyPath: dbPath, zone: pkZone, clock: { nowSec })
            let resolved = try await DoseDueSlots.resolve(store: verifyStore, nowSec: nowSec, zone: pkZone)
            try await verifyStore.close()
            let slotState = try XCTUnwrap(resolved.due.first(where: { $0.slotKey == "sched:sched_r3_caf:\(today.description)" }))
            XCTAssertEqual(slotState.snoozedUntilSec, nowSec + DoseSnoozes.lastsSec)
        }

        // 4. Legacy snooze migration during snapshot build skips SQLite write when pre-write intent fails.
        do {
            let legacyDir = root.appendingPathComponent("legacy-snooze", isDirectory: true)
            try FileManager.default.createDirectory(at: legacyDir, withIntermediateDirectories: true)
            let legacySuite = "goose.tests.r3.legacy.\(UUID().uuidString)"
            let legacyDefaults = try XCTUnwrap(UserDefaults(suiteName: legacySuite))
            defer { legacyDefaults.removePersistentDomain(forName: legacySuite) }
            legacyDefaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)
            let legacyPrefs = GooseDosePrefs(defaults: legacyDefaults, directory: legacyDir)
            try legacyPrefs.setNativeAvailable(true)

            let legacyDbPath = legacyDir.appendingPathComponent(WidgetSnapshot.biohackFileName).path
            let legacySeed = try SqliteBiohackStore(path: legacyDbPath, zone: pkZone, clock: { nowSec }, observesSuspensionNotifications: false)
            try await legacySeed.upsertSchedule(try DoseSchedule(
                id: "sched_legacy",
                compoundId: "caffeine",
                startEpochSec: nowSec - 2 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(100, .mg), intervalHours: 24,
                                      durationDays: 60, targetLocalMin: 8 * 60)],
                startDayIso: today.plusDays(-2).description
            ))
            try await legacySeed.close()

            let legacyToken = legacyPrefs.scheduleToken("sched_legacy")
            let legacyEnd = nowSec + 900
            legacyPrefs.oldSnoozes = [legacyToken: legacyEnd]

            let legacyRunner = GooseWidgetActionRunner(
                storeDirectory: legacyDir,
                prefs: legacyPrefs,
                timeZone: perth,
                nowMs: { nowSec * 1_000 },
                notify: {},
                notificationCenter: RecordingNotificationCenter()
            )
            let snap = await JournalContainerMarker.$writeFault.withValue({ phase in
                if phase == .widgetIntentPreCommit { throw POSIXError(.EACCES) }
            }) {
                await legacyRunner.snapshot()
            }
            XCTAssertNotNil(snap)
            XCTAssertEqual(legacyPrefs.oldSnoozes[legacyToken], legacyEnd, "Legacy snooze must stay queued when pre-write intent fails")
            let verifyLegacy = try SqliteBiohackStore(readOnlyPath: legacyDbPath, zone: pkZone, clock: { nowSec })
            let legacyDue = try await DoseDueSlots.resolve(store: verifyLegacy, nowSec: nowSec, zone: pkZone)
            try await verifyLegacy.close()
            XCTAssertNil(legacyDue.due.first?.snoozedUntilSec, "Legacy snooze must NOT write to SQLite when pre-write intent fails")
        }
    }

    // MARK: - Phase 4 Blocker R4: Live SleepTarget Wind-Down Parity Across Distinct Suites & Terminated Widget Snooze

    @MainActor
    func testWindDownAlertsRespectLiveSleepTargetAcrossDistinctSuitesBeforeAndAfterTerminatedWidgetSnooze() async throws {
        let perth = try XCTUnwrap(TimeZone(identifier: "Australia/Perth"))
        let pkZone = PkZone.timeZone(perth)
        // 2026-12-30 18:05+08:00: evening before all three wind-down times (21:15, 22:27, 23:39) with an 18:00 due dose.
        let nowSec: Int64 = 1_798_625_100
        let now = Date(timeIntervalSince1970: TimeInterval(nowSec))
        let today = DoseDueSlots.logicalDay(nowSec: nowSec, zone: pkZone)
        let tomorrow = today.plusDays(1)
        XCTAssertEqual(today.description, "2026-12-30")

        // 06:00 wake, default 480m sleep need ->
        //   70%  (336m): bed 00:24 (+1d), reminder 23:39
        //   85%  (408m): bed 23:12,       reminder 22:27
        //   100% (480m): bed 22:00,       reminder 21:15
        let cases: [(target: SleepTarget, expectedScaledMinutes: Double, reminderHour: Int, reminderMinute: Int)] = [
            (.getBy, 336, 23, 39),
            (.perform, 408, 22, 27),
            (.peak, 480, 21, 15),
        ]

        let wrong100TodayAt = DoseDueSlots.instant(ofLocalSecond: (21 * 60 + 15) * 60, onDay: today, zone: pkZone)
        let wrong100TomorrowAt = DoseDueSlots.instant(ofLocalSecond: (21 * 60 + 15) * 60, onDay: tomorrow, zone: pkZone)
        let wrong100TodayId = GooseNotificationReconciler.requestIdentifier(.bedtime, String(wrong100TodayAt))
        let wrong100TomorrowId = GooseNotificationReconciler.requestIdentifier(.bedtime, String(wrong100TomorrowAt))

        for spec in cases {
            let files = try GooseBackupExportTests.Scratch()
            let appSuite = "goose.tests.r4.app.\(UUID().uuidString)"
            let sharedSuite = "goose.tests.r4.shared.\(UUID().uuidString)"
            let appDefaults = try XCTUnwrap(UserDefaults(suiteName: appSuite))
            let sharedDefaults = try XCTUnwrap(UserDefaults(suiteName: sharedSuite))
            let previousPages = GoalPreferences.standard
            let previousFiles = GooseInSample.files
            defer {
                if GoalPreferences.standard === appDefaults { GoalPreferences.standard = previousPages }
                if GooseInSample.files == .folder(files.root) { GooseInSample.files = previousFiles }
                appDefaults.removePersistentDomain(forName: appSuite)
                sharedDefaults.removePersistentDomain(forName: sharedSuite)
            }

            // Mirror production separation: SleepPlanner writes wakeMinutes & SleepTarget ONLY to live appDefaults,
            // while reminders and widget state live in sharedDefaults (where SleepTarget.key is unset).
            appDefaults.set(6 * 60, forKey: "goose.sleepPlanner.wakeMinutes")
            appDefaults.set(spec.target.rawValue, forKey: SleepTarget.key)
            XCTAssertNil(sharedDefaults.object(forKey: SleepTarget.key), "App Group suite must NOT carry SleepTarget.key")

            sharedDefaults.set(true, forKey: GooseReminderKind.dose.key)
            sharedDefaults.set(true, forKey: GooseReminderKind.bedtime.key)
            sharedDefaults.set(GooseDosePrefs.termsVersion, forKey: GooseDosePrefs.consentVersionKey)

            let sendableAppDefaults = GooseSendableDefaults(appDefaults)
            let ledger = GooseOffloadLedger { files.root.appendingPathComponent("revision.json") }
            let store = GooseStoreCoordinator(
                whoopHandle: GooseWhoopStoreHandle { try await WhoopStore(path: files.corePath, clockNowMs: { nowSec * 1_000 }) },
                openBiohack: {
                    try SqliteBiohackStore(path: files.journalPath, zone: pkZone, clock: { nowSec },
                                           observesSuspensionNotifications: false)
                },
                offloadLedger: ledger,
                admission: GooseWriterAdmission(),
                revisions: GooseStoreRevisions(),
                sessionClock: .fixed(instant: now, zone: perth),
                chosenWakeMinute: { GooseWristAlarm.chosenWakeMinute(in: sendableAppDefaults.defaults) },
                chosenSleepTarget: { SleepTarget.chosen(in: sendableAppDefaults.defaults) }
            )
            let analysis = GooseAnalysisRunner(store: store, ledger: ledger, body: {
                GooseBody.entered([sendableAppDefaults.defaults], sample: store.sessionClock.snapshot())
            })
            let model = GooseAppModel(
                arguments: ["Goose"],
                defaults: sharedDefaults,
                store: store,
                liveActivity: GooseLiveActivityController(driver: UnavailableLiveActivityDriver()),
                readHealth: { .notRequested },
                requestHealth: { .notRequested },
                analysis: analysis,
                backupStagingRoot: files.staging,
                ownPages: appDefaults,
                ownFiles: .folder(files.root),
                sampleRoot: files.root.appendingPathComponent("sample", isDirectory: true)
            )

            await model.start()
            await model.settlePresence()
            model.acceptConsent()
            model.completeOnboarding()
            await model.settle()
            XCTAssertTrue(GooseDoseReminders.live(model))

            // Seed an 18:00 due dose so the terminated widget can execute Snooze against the same store.
            let journal = try await store.withJournal { journal, _ in journal }
            try await journal.upsertSchedule(try DoseSchedule(
                id: "evening_mag",
                compoundId: "magnesium_glycinate",
                startEpochSec: nowSec - 2 * 86_400,
                steps: [TitrationStep(stepIndex: 0, doseQuantity: DoseQuantity(300, .mg), intervalHours: 24,
                                      durationDays: 60, targetLocalMin: 18 * 60)],
                startDayIso: today.plusDays(-2).description
            ))

            let center = RecordingNotificationCenter()
            let reminders = GooseDoseReminders(defaults: sharedDefaults, appDefaults: appDefaults, center: center)
            await reminders.reconcileNow(model)

            // Host must cache the target-scaled minutes ONCE into sharedDefaults.
            let cached = try XCTUnwrap(GooseNotificationReconciler.cachedBedtimeInputs(in: sharedDefaults))
            XCTAssertEqual(cached.wakeMinute, 6 * 60)
            XCTAssertEqual(cached.needMinutes, spec.expectedScaledMinutes, accuracy: 0.001, "Target \(spec.target.rawValue)%")

            let expectedTodayAt = DoseDueSlots.instant(
                ofLocalSecond: Int64((spec.reminderHour * 60 + spec.reminderMinute) * 60),
                onDay: today,
                zone: pkZone
            )
            let expectedTomorrowAt = DoseDueSlots.instant(
                ofLocalSecond: Int64((spec.reminderHour * 60 + spec.reminderMinute) * 60),
                onDay: tomorrow,
                zone: pkZone
            )
            let expectedTodayId = GooseNotificationReconciler.requestIdentifier(.bedtime, String(expectedTodayAt))
            let expectedTomorrowId = GooseNotificationReconciler.requestIdentifier(.bedtime, String(expectedTomorrowAt))

            let hostTodayReq = try XCTUnwrap(
                center.pendingById[expectedTodayId],
                "Host must schedule today's wind-down for \(spec.target.rawValue)% at \(spec.reminderHour):\(spec.reminderMinute)"
            )
            let hostTodayTrigger = try XCTUnwrap(hostTodayReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(hostTodayTrigger.timeInterval, TimeInterval(expectedTodayAt - nowSec), accuracy: 1.0)

            let hostTomorrowReq = try XCTUnwrap(
                center.pendingById[expectedTomorrowId],
                "Host must schedule tomorrow's wind-down for \(spec.target.rawValue)% at \(spec.reminderHour):\(spec.reminderMinute)"
            )
            let hostTomorrowTrigger = try XCTUnwrap(hostTomorrowReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(hostTomorrowTrigger.timeInterval, TimeInterval(expectedTomorrowAt - nowSec), accuracy: 1.0)

            if spec.target != .peak {
                XCTAssertNil(center.pendingById[wrong100TodayId], "Must NOT schedule 100%-fallback 21:15 alert today for \(spec.target.rawValue)%")
                XCTAssertNil(center.pendingById[wrong100TomorrowId], "Must NOT schedule 100%-fallback 21:15 alert tomorrow for \(spec.target.rawValue)%")
            }

            // Terminate the host completely before running the widget Snooze using ONLY sharedDefaults.
            model.exitSample()
            await model.settle()
            await model.settlePresence()
            await model.launchSweep?.value
            await analysis.settle()
            try await store.closeForGood()

            let widgetPrefs = GooseDosePrefs(defaults: sharedDefaults, directory: files.root)
            try widgetPrefs.setNativeAvailable(true)
            let runner = GooseWidgetActionRunner(
                storeDirectory: files.root,
                prefs: widgetPrefs,
                timeZone: perth,
                nowMs: { nowSec * 1_000 },
                notify: {},
                notificationCenter: center
            )

            let widgetSnapRaw = await runner.snapshot()
            let widgetSnap = try XCTUnwrap(widgetSnapRaw)
            let snoozeSlot = try XCTUnwrap(widgetSnap.snoozable?.slot)
            let snoozeOutcome = await SnoozeDoseIntent(slot: snoozeSlot).execute(using: runner)
            XCTAssertTrue(snoozeOutcome.snoozed)
            XCTAssertNil(snoozeOutcome.notice)

            // Verify both today and tomorrow wind-down timestamps are IDENTICAL after host-terminated widget Snooze.
            let widgetTodayReq = try XCTUnwrap(
                center.pendingById[expectedTodayId],
                "Terminated-host widget Snooze must preserve today's exact wind-down timestamp for \(spec.target.rawValue)%"
            )
            let widgetTodayTrigger = try XCTUnwrap(widgetTodayReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(widgetTodayTrigger.timeInterval, TimeInterval(expectedTodayAt - nowSec), accuracy: 1.0)

            let widgetTomorrowReq = try XCTUnwrap(
                center.pendingById[expectedTomorrowId],
                "Terminated-host widget Snooze must preserve tomorrow's exact wind-down timestamp for \(spec.target.rawValue)%"
            )
            let widgetTomorrowTrigger = try XCTUnwrap(widgetTomorrowReq.trigger as? UNTimeIntervalNotificationTrigger)
            XCTAssertEqual(widgetTomorrowTrigger.timeInterval, TimeInterval(expectedTomorrowAt - nowSec), accuracy: 1.0)

            if spec.target != .peak {
                XCTAssertNil(center.pendingById[wrong100TodayId], "Widget Snooze must NOT overwrite today's alert with 100%-fallback 21:15")
                XCTAssertNil(center.pendingById[wrong100TomorrowId], "Widget Snooze must NOT overwrite tomorrow's alert with 100%-fallback 21:15")
            }
            let bedtimeCount = center.pendingById.values.filter { $0.identifier.hasPrefix("goose.alerts.bedtime.") }.count
            XCTAssertEqual(bedtimeCount, Int(GooseNotificationReconciler.horizonDays), "No duplicate or double-scaled bedtime alerts")
        }
    }
}

@MainActor
final class GooseDeliveryTests: XCTestCase {
    func testLaunchInterruptedBeforeTheFirstActiveSceneLeavesOneRedactedSummary() throws {
        let folder = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: folder) }
        let marker = GooseLaunchMarker(folder: folder)
        try marker.begin()
        try marker.begin()
        marker.settled()
        try marker.begin()
        marker.settled()
        let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
        XCTAssertEqual(files.count, 1)
        XCTAssertEqual(try String(contentsOf: XCTUnwrap(files.first), encoding: .utf8), "Previous launch interrupted")
    }

    func testDenialStaleCompletionAndRestart() async throws {
        let suite = UUID().uuidString
        let defaults = try XCTUnwrap(UserDefaults(suiteName: suite))
        defer { defaults.removePersistentDomain(forName: suite) }
        let ledger = GooseDeliveryLedger(defaults: defaults)
        var live = false
        var sent = [String]()
        var removed = [String]()
        func deliver(_ ledger: GooseDeliveryLedger, revoke: Bool = false, fail: Bool = false) async throws {
            try await ledger.deliver(id: "first", current: { live }, send: {
                if fail { throw CocoaError(.fileWriteUnknown) }
                sent.append("first")
                if revoke { live = false }
            }, retract: { removed.append("first") })
        }
        try await deliver(ledger)
        XCTAssertTrue(sent.isEmpty)
        live = true
        try await deliver(ledger, revoke: true)
        XCTAssertEqual(removed, ["first"])
        live = true
        do {
            try await deliver(ledger, fail: true)
            XCTFail("A failed system write must remain retryable")
        } catch is CocoaError {}
        try await deliver(ledger)
        try await deliver(GooseDeliveryLedger(defaults: defaults))
        XCTAssertEqual(sent, ["first", "first"])
    }
}
