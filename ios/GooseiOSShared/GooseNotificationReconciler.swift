import CryptoKit
import Foundation
import GooseAppState
import GooseBiohack
@preconcurrency import UserNotifications

/// Alert kinds shared between the host app (`GooseDoseReminders`) and the widget/intent notification reconciler
/// (`GooseNotificationReconciler`). Phone alerts use opaque hashed identifiers and generic copy with zero userInfo.
enum GooseReminderKind: String, CaseIterable, Sendable {
    case dose, bedtime, inactivity, calls, doseBuzz, lowBattery

    var isWrist: Bool { self == .calls || self == .doseBuzz || self == .lowBattery }
    var key: String { "goose.alerts." + rawValue }

    var title: String {
        switch self {
        case .dose: "Dose reminders"
        case .bedtime: "Bedtime reminder"
        case .inactivity: "Sitting still"
        case .calls: "Calls"
        case .doseBuzz: "Doses that are due"
        case .lowBattery: "Low battery"
        }
    }
}

/// Store only opaque identifiers. A refused, interrupted or superseded write can be attempted again.
@MainActor
protocol GooseNotificationCenter: Sendable {
    func requestAuthorization(options: UNAuthorizationOptions) async throws -> Bool
    func pendingNotificationRequests() async -> [UNNotificationRequest]
    func authorizationStatus() async -> UNAuthorizationStatus
    func deliveredNotificationIdentifiers() async -> Set<String>
    func add(_ request: UNNotificationRequest) async throws
    func removePendingNotificationRequests(withIdentifiers identifiers: [String])
    func removeDeliveredNotifications(withIdentifiers identifiers: [String])
}

@MainActor
struct SystemNotificationCenter: GooseNotificationCenter {
    nonisolated init() {}

    func requestAuthorization(options: UNAuthorizationOptions) async throws -> Bool {
        try await UNUserNotificationCenter.current().requestAuthorization(options: options)
    }

    func pendingNotificationRequests() async -> [UNNotificationRequest] {
        await UNUserNotificationCenter.current().pendingNotificationRequests()
    }

    func authorizationStatus() async -> UNAuthorizationStatus {
        await UNUserNotificationCenter.current().notificationSettings().authorizationStatus
    }

    func deliveredNotificationIdentifiers() async -> Set<String> {
        Set(await UNUserNotificationCenter.current().deliveredNotifications().map(\.request.identifier))
    }

    func add(_ request: UNNotificationRequest) async throws {
        try await UNUserNotificationCenter.current().add(request)
    }

    func removePendingNotificationRequests(withIdentifiers identifiers: [String]) {
        UNUserNotificationCenter.current().removePendingNotificationRequests(withIdentifiers: identifiers)
    }

    func removeDeliveredNotifications(withIdentifiers identifiers: [String]) {
        UNUserNotificationCenter.current().removeDeliveredNotifications(withIdentifiers: identifiers)
    }
}

@MainActor
final class GooseDeliveryLedger {
    static let storageKey = "goose.delivered.v1"

    private let defaults: UserDefaults
    private let key = GooseDeliveryLedger.storageKey
    private var sending: Set<String> = []

    init(defaults: UserDefaults = .standard) { self.defaults = defaults }

    var hasEntries: Bool {
        !(defaults.stringArray(forKey: key) ?? []).isEmpty
    }

    func forget(_ ids: Set<String>) {
        guard !ids.isEmpty else { return }
        defaults.set((defaults.stringArray(forKey: key) ?? []).filter { !ids.contains($0) }, forKey: key)
    }

    @discardableResult
    func deliver(id: String, current: @MainActor () -> Bool, send: @MainActor () async throws -> Void,
                 retract: @MainActor () -> Void) async throws -> Bool {
        guard current(), !Task.isCancelled, sending.insert(id).inserted else { return false }
        defer { sending.remove(id) }
        if defaults.stringArray(forKey: key)?.contains(id) == true { return true }
        try await send()
        guard current(), !Task.isCancelled else { retract(); return false }
        var ids = defaults.stringArray(forKey: key) ?? []
        ids.append(id)
        defaults.set(Array(ids.suffix(256)), forKey: key)
        return true
    }
}

/// One planned opaque notification request (never carries compound names, amounts, schedule ids, or userInfo).
struct GooseNotificationPlan: Sendable, Equatable {
    let kind: GooseReminderKind
    let id: String
    let title: String
    let at: Int64

    init(_ kind: GooseReminderKind, title: String, key: String, at: Int64) {
        self.kind = kind
        self.id = GooseNotificationReconciler.requestIdentifier(kind, key)
        self.title = title
        self.at = at
    }
}

/// Explicit outcome of notification reconciliation so both host and widget callers surface scheduling failures cleanly.
enum GooseNotificationReconcileOutcome: Equatable, Sendable {
    case reconciled(scheduledIds: [String], removedIds: [String])
    case disabled
    case cancelledOrStale
    case notAuthorized
    case readFailed
    case scheduleFailed(scheduledIds: [String], failedIds: [String])
}

/// Thread-safe `UserDefaults` transport across actor boundaries (Apple documents `UserDefaults` as thread-safe,
/// matching `GooseDosePrefs`'s `@unchecked Sendable` contract under Swift strict concurrency).
struct GooseSendableDefaults: @unchecked Sendable {
    let defaults: UserDefaults

    init(_ defaults: UserDefaults) {
        self.defaults = defaults
    }
}

/// Single shared notification reconciliation owner compiled into both `GooseiOS` and `GooseiOSWidgets`.
/// Enforces the 7-day horizon, <= 50 pending cap (42 dose + 7 bedtime + 1 inactivity < 64), SHA-256 opaque IDs,
/// generic "Goose" / "A dose is due" copy with zero userInfo, and preservation of prior pending requests on SQLite failure.
enum GooseNotificationReconciler {
    /// Multi-day scheduling window (today + next 6 biological days) so overnight suspension never drops tomorrow's reminder.
    static let horizonDays: Int64 = 7
    /// Strictly below iOS's 64-pending-notification ceiling, leaving headroom for bedtime, inactivity and system requests.
    static let maxDoseNotifications = 42
    static let maxBedtimeNotifications = 7
    static let maxPendingNotifications = 50

    /// Lightweight numeric bedtime-planner inputs mirrored from the host so widget intents can also reconcile bedtime slots
    /// without opening the strap database. `cachedSleepNeedMinutesKey` stores the host's ALREADY `SleepTarget`-scaled
    /// minutes (single owner: host applies `SleepTarget.minutes(of:)` once; the reconciler never scales a second time).
    /// Never stores compound names, amounts, or personal notes.
    static let cachedWakeMinuteKey = "goose.alerts.bedtime.wake_minute"
    static let cachedSleepNeedMinutesKey = "goose.alerts.bedtime.sleep_need_minutes"

    static func requestIdentifier(_ kind: GooseReminderKind, _ key: String) -> String {
        let digest = SHA256.hash(data: Data(key.utf8)).map { String(format: "%02x", $0) }.joined()
        return kind.key + "." + digest
    }

    /// Caches the host's wake minute and target-scaled sleep need minutes (`SleepTarget.minutes(of:)`) into the shared
    /// App Group defaults so terminated-host widget reconciliation computes identical wind-down timestamps without
    /// double-applying `SleepTarget` scaling.
    static func cacheBedtimeInputs(wakeMinute: Int?, needMinutes: Double?, in defaults: UserDefaults) {
        if let wakeMinute, (0..<1_440).contains(wakeMinute), let needMinutes, needMinutes.isFinite, needMinutes > 0 {
            defaults.set(wakeMinute, forKey: cachedWakeMinuteKey)
            defaults.set(needMinutes, forKey: cachedSleepNeedMinutesKey)
        } else {
            defaults.removeObject(forKey: cachedWakeMinuteKey)
            defaults.removeObject(forKey: cachedSleepNeedMinutesKey)
        }
    }

    static func cachedBedtimeInputs(in defaults: UserDefaults) -> (wakeMinute: Int, needMinutes: Double)? {
        guard let wake = defaults.object(forKey: cachedWakeMinuteKey) as? Int,
              (0..<1_440).contains(wake),
              let need = defaults.object(forKey: cachedSleepNeedMinutesKey) as? Double,
              need.isFinite, need > 0
        else { return nil }
        return (wake, need)
    }

    /// Migrates reminder switches and delivery ledger keys once from `UserDefaults.standard` into the shared App Group
    /// defaults so an existing install keeps its reminder settings visible to both host and widget processes.
    static func migrateStandardDefaultsIfNeeded(into shared: UserDefaults, from standard: UserDefaults = .standard) {
        guard shared !== standard else { return }
        for kind in GooseReminderKind.allCases where shared.object(forKey: kind.key) == nil {
            if let existing = standard.object(forKey: kind.key) {
                shared.set(existing, forKey: kind.key)
            }
        }
        if shared.object(forKey: GooseDeliveryLedger.storageKey) == nil,
           let delivered = standard.stringArray(forKey: GooseDeliveryLedger.storageKey) {
            shared.set(delivered, forKey: GooseDeliveryLedger.storageKey)
        }
    }

    /// Resolves today's open/snoozed due slots plus upcoming open slots across the multi-day horizon from `store`.
    /// Throws on any SQLite read error so callers preserve prior pending notifications rather than clearing them.
    static func planDoseNotifications(
        store: SqliteBiohackStore,
        nowSec: Int64,
        zone: PkZone,
        includeUpcoming: Bool = true,
        horizonDays: Int64 = horizonDays,
        maxCount: Int = maxDoseNotifications
    ) async throws -> (dueState: DoseDueState, plans: [GooseNotificationPlan]) {
        let day = DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone)
        let state = try await DoseDueSlots.resolve(store: store, nowSec: nowSec, zone: zone)
        var futureOpenSlots: [DaySlot] = []
        if includeUpcoming, horizonDays > 1 {
            let active = try await store.readableSchedules().schedules.filter(\.active)
            if !active.isEmpty {
                let fromDay = day.plusDays(1)
                let lastDay = day.plusDays(horizonDays - 1)
                let evidence = try await store.slotDoses(active, from: day, to: lastDay, nowSec: nowSec, zone: zone)
                    .map(DoseDueSlots.DoseEvidence.init)
                let skipped = DoseDueSlots.skippedSlotKeys(try await store.listFoodSuppressions(), schedules: active, zone: zone)
                let upcoming = DoseDueSlots.days(
                    from: fromDay,
                    to: lastDay,
                    nowSec: nowSec,
                    zone: zone,
                    schedules: active,
                    doses: evidence,
                    skippedSlotKeys: skipped
                )
                for slot in upcoming where slot.result == .comingUp && slot.dueAtSec > nowSec {
                    if try await store.findDoseByExternalRef(slot.slotKey) == nil {
                        futureOpenSlots.append(slot)
                    }
                }
            }
        }
        guard state.dayIso == day.description else {
            return (state, [])
        }
        var dosePlans: [GooseNotificationPlan] = []
        var seenSlots = Set<String>()
        for dose in state.due where !dose.alreadyLogged {
            seenSlots.insert(dose.slotKey)
            let at = dose.snoozedUntilSec ?? dose.dueAtSec
            let event = "\(dose.slotKey)|\(at)"
            dosePlans.append(GooseNotificationPlan(.dose, title: "A dose is due", key: event, at: at))
        }
        if includeUpcoming {
            for slot in futureOpenSlots where seenSlots.insert(slot.slotKey).inserted {
                let event = "\(slot.slotKey)|\(slot.dueAtSec)"
                dosePlans.append(GooseNotificationPlan(.dose, title: "A dose is due", key: event, at: slot.dueAtSec))
            }
        }
        let capped = Array(dosePlans.sorted { ($0.at, $0.id) < ($1.at, $1.id) }.prefix(maxCount))
        return (state, capped)
    }

    /// Resolves planned bedtime wind-down notifications across today and future horizon days from `store` + planner inputs.
    /// `needMinutes` must already be scaled by the wearer's chosen `SleepTarget` (single owner: host scales once and caches);
    /// this function never applies percentage scaling a second time.
    /// Throws on any SQLite read error so callers preserve prior pending notifications rather than clearing them.
    static func planBedtimeNotifications(
        store: SqliteBiohackStore,
        nowSec: Int64,
        zone: PkZone,
        todayBedtime: GooseBedtime?,
        wakeMinute: Int?,
        needMinutes: Double?,
        horizonDays: Int64 = horizonDays,
        maxCount: Int = maxBedtimeNotifications
    ) async throws -> [GooseNotificationPlan] {
        let day = DoseDueSlots.logicalDay(nowSec: nowSec, zone: zone)
        var bedtimePlans: [GooseNotificationPlan] = []
        var seenBedtimes = Set<Int64>()

        if let todayBedtime {
            if todayBedtime.source == .planned,
               let at = GooseBedtime.reminder(at: todayBedtime.epochSec, now: nowSec),
               seenBedtimes.insert(at).inserted {
                bedtimePlans.append(GooseNotificationPlan(.bedtime, title: "Time to wind down", key: String(at), at: at))
            }
        } else {
            let todayWindow = DoseDueSlots.logicalDayWindow(day, zone: zone)
            let loggedToday = try await store.metabolicLog(day.description)?.bedtimeEpochSec
            var plannedToday: Int64?
            if loggedToday == nil, let wakeMinute, (0..<1_440).contains(wakeMinute), let needMinutes, needMinutes.isFinite, needMinutes > 0 {
                plannedToday = GooseBedtime.bedBy(wakeMinute: wakeMinute, needMinutes: needMinutes, nowSec: nowSec, zone: zone)
            }
            let resolvedToday = GooseBedtime.resolve(
                windowStart: todayWindow.start,
                windowEnd: todayWindow.end,
                zone: zone,
                logged: loggedToday,
                planned: plannedToday
            )
            if resolvedToday.source == .planned,
               let at = GooseBedtime.reminder(at: resolvedToday.epochSec, now: nowSec),
               seenBedtimes.insert(at).inserted {
                bedtimePlans.append(GooseNotificationPlan(.bedtime, title: "Time to wind down", key: String(at), at: at))
            }
        }

        if horizonDays > 1 {
            let futureDays = (1..<horizonDays).map { day.plusDays($0) }
            var loggedByDay: [String: Int64] = [:]
            for targetDay in futureDays {
                if let at = try await store.metabolicLog(targetDay.description)?.bedtimeEpochSec {
                    loggedByDay[targetDay.description] = at
                }
            }
            for targetDay in futureDays {
                let window = DoseDueSlots.logicalDayWindow(targetDay, zone: zone)
                let logged = loggedByDay[targetDay.description]
                var planned: Int64?
                if logged == nil, let wakeMinute, (0..<1_440).contains(wakeMinute), let needMinutes, needMinutes.isFinite, needMinutes > 0 {
                    let anchor = max(nowSec, DoseDueSlots.localHour(16, ofDayAt: window.start, zone: zone))
                    planned = GooseBedtime.bedBy(wakeMinute: wakeMinute, needMinutes: needMinutes, nowSec: anchor, zone: zone)
                }
                let resolved = GooseBedtime.resolve(
                    windowStart: window.start,
                    windowEnd: window.end,
                    zone: zone,
                    logged: logged,
                    planned: planned
                )
                if resolved.source == .planned,
                   let at = GooseBedtime.reminder(at: resolved.epochSec, now: nowSec),
                   seenBedtimes.insert(at).inserted {
                    bedtimePlans.append(GooseNotificationPlan(.bedtime, title: "Time to wind down", key: String(at), at: at))
                }
            }
        }

        return Array(bedtimePlans.sorted { ($0.at, $0.id) < ($1.at, $1.id) }.prefix(maxCount))
    }

    /// Reconciles pending `UNNotificationRequest`s for `managedKinds` against `plans`, removing obsolete requests,
    /// enforcing the <= 50 cap and authorization check, and delivering opaque requests through `GooseDeliveryLedger`.
    @MainActor
    static func applyPlans(
        _ plans: [GooseNotificationPlan],
        managedKinds: Set<GooseReminderKind>,
        shouldSchedule: Bool,
        nowSec: @MainActor () -> Int64,
        center: any GooseNotificationCenter,
        ledger: GooseDeliveryLedger,
        maxPending: Int = maxPendingNotifications,
        isCurrent: @MainActor () -> Bool = { true },
        isPlanStillWanted: @MainActor (GooseNotificationPlan) -> Bool = { _ in true },
        onAccepted: @MainActor (GooseNotificationPlan) -> Void = { _ in }
    ) async -> GooseNotificationReconcileOutcome {
        let managedPrefixes = managedKinds.map { $0.key + "." }
        let pending = await center.pendingNotificationRequests()
        guard isCurrent() else { return .cancelledOrStale }

        let alreadyPending = Set(pending.map(\.identifier))
        let owned = Set(pending.map(\.identifier).filter { id in
            managedPrefixes.contains(where: { id.hasPrefix($0) })
        })
        let cappedPlans = Array(plans.sorted { ($0.at, $0.id) < ($1.at, $1.id) }.prefix(maxPending))
        let desiredIds = Set(cappedPlans.map(\.id))
        let obsolete = owned.subtracting(desiredIds)
        if !obsolete.isEmpty {
            center.removePendingNotificationRequests(withIdentifiers: Array(obsolete))
            ledger.forget(obsolete)
        }

        guard shouldSchedule else {
            return .disabled
        }

        let status = await center.authorizationStatus()
        guard isCurrent() else { return .cancelledOrStale }
        guard status == .authorized else {
            return .notAuthorized
        }

        let delivered = await center.deliveredNotificationIdentifiers()
        var scheduledIds: [String] = []
        var failedIds: [String] = []

        for plan in cappedPlans {
            guard isCurrent() else { return .cancelledOrStale }
            do {
                var authorized = true
                @MainActor func stillWanted() -> Bool {
                    guard isCurrent(), authorized else { return false }
                    return isPlanStillWanted(plan)
                }
                let accepted = try await ledger.deliver(id: plan.id, current: stillWanted, send: {
                    guard !alreadyPending.contains(plan.id), !delivered.contains(plan.id) else { return }
                    authorized = await center.authorizationStatus() == .authorized
                    guard stillWanted() else { return }
                    let content = UNMutableNotificationContent()
                    content.title = "Goose"
                    content.body = plan.title
                    content.sound = .default
                    let delay = plan.at - nowSec()
                    let trigger = delay > 0
                        ? UNTimeIntervalNotificationTrigger(timeInterval: TimeInterval(delay), repeats: false)
                        : nil
                    try await center.add(UNNotificationRequest(identifier: plan.id, content: content, trigger: trigger))
                    authorized = await center.authorizationStatus() == .authorized
                }, retract: {
                    center.removePendingNotificationRequests(withIdentifiers: [plan.id])
                    center.removeDeliveredNotifications(withIdentifiers: [plan.id])
                })
                if accepted, stillWanted() {
                    scheduledIds.append(plan.id)
                    onAccepted(plan)
                }
            } catch {
                if isCurrent() {
                    failedIds.append(plan.id)
                }
            }
        }

        if !failedIds.isEmpty {
            return .scheduleFailed(scheduledIds: scheduledIds, failedIds: failedIds)
        }
        return .reconciled(scheduledIds: scheduledIds, removedIds: Array(obsolete).sorted())
    }

    /// Reconciles dose and (when configured) bedtime notifications directly from an open `SqliteBiohackStore`,
    /// callable from widget intents even when the host app is terminated.
    /// On any SQLite read error, returns `.readFailed` BEFORE modifying pending notifications so prior requests stay intact.
    static func reconcileFromStore(
        _ store: SqliteBiohackStore,
        defaults: GooseSendableDefaults,
        nowSec: Int64,
        zone: PkZone,
        center: any GooseNotificationCenter,
        isCurrent: @MainActor @Sendable () -> Bool = { true }
    ) async -> GooseNotificationReconcileOutcome {
        let rawDefaults = defaults.defaults
        let doseEnabled = rawDefaults.bool(forKey: GooseReminderKind.dose.key)
        let bedtimeConfigured = rawDefaults.object(forKey: GooseReminderKind.bedtime.key) != nil
        let bedtimeEnabled = rawDefaults.bool(forKey: GooseReminderKind.bedtime.key)

        if !doseEnabled && !bedtimeEnabled {
            let hasLedgerEntries = await MainActor.run {
                GooseDeliveryLedger(defaults: defaults.defaults).hasEntries
            }
            if !hasLedgerEntries {
                return .disabled
            }
        }

        var plans: [GooseNotificationPlan] = []
        var managedKinds: Set<GooseReminderKind> = [.dose]
        let cachedBedtime = cachedBedtimeInputs(in: rawDefaults)

        do {
            if doseEnabled {
                let (_, dosePlans) = try await planDoseNotifications(
                    store: store,
                    nowSec: nowSec,
                    zone: zone,
                    includeUpcoming: true
                )
                plans += dosePlans
            }
            if bedtimeEnabled {
                let bedtimePlans = try await planBedtimeNotifications(
                    store: store,
                    nowSec: nowSec,
                    zone: zone,
                    todayBedtime: nil,
                    wakeMinute: cachedBedtime?.wakeMinute,
                    needMinutes: cachedBedtime?.needMinutes
                )
                // Only manage/prune bedtime requests when we have full planner context (or explicit logged bedtimes),
                // so a widget run before the host mirrors planner inputs never wipes host-scheduled bedtime alerts.
                if cachedBedtime != nil {
                    managedKinds.insert(.bedtime)
                    plans += bedtimePlans
                } else if !bedtimePlans.isEmpty {
                    plans += bedtimePlans
                }
            } else if bedtimeConfigured {
                managedKinds.insert(.bedtime)
            }
        } catch {
            return .readFailed
        }

        let finalPlans = plans
        let finalManaged = managedKinds
        let shouldSchedule = doseEnabled || bedtimeEnabled
        return await applyPlansOnMainActor(
            finalPlans,
            managedKinds: finalManaged,
            shouldSchedule: shouldSchedule,
            nowSec: nowSec,
            defaults: defaults,
            center: center,
            isCurrent: isCurrent
        )
    }

    @MainActor
    private static func applyPlansOnMainActor(
        _ plans: [GooseNotificationPlan],
        managedKinds: Set<GooseReminderKind>,
        shouldSchedule: Bool,
        nowSec: Int64,
        defaults: GooseSendableDefaults,
        center: any GooseNotificationCenter,
        isCurrent: @MainActor () -> Bool
    ) async -> GooseNotificationReconcileOutcome {
        let ledger = GooseDeliveryLedger(defaults: defaults.defaults)
        return await applyPlans(
            plans,
            managedKinds: managedKinds,
            shouldSchedule: shouldSchedule,
            nowSec: { nowSec },
            center: center,
            ledger: ledger,
            isCurrent: isCurrent
        )
    }
}
