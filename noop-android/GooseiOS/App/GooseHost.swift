import Foundation
import os
import GooseAppState
import GooseBiohack
import Observation
import StrandAnalytics
import StrandCore
import WhoopStore
@preconcurrency import UserNotifications

/// Replaces upstream `AppModel`'s static helpers in the adopted BLE files (`up:Strand/BLE/FrameRouter.swift:852,872,927`,
/// `LiveState.swift:753`, `BLEManager.swift:1542,5693`). Nonisolated: the callers run on the CoreBluetooth path
/// and must not hop to the main actor to format a log line.
enum GooseHost {
    /// `HH:mm:ss` in the phone's current zone. A `Sendable` format style, so it is safe from any thread.
    private static let clock = Date.VerbatimFormatStyle(
        format: "\(hour: .twoDigits(clock: .twentyFourHour, hourCycle: .zeroBased)):\(minute: .twoDigits):\(second: .twoDigits)",
        timeZone: .autoupdatingCurrent, calendar: Calendar(identifier: .gregorian))

    /// `AppModel.stamped(_:)`: a log line prefixed with the wall-clock time.
    static func stamped(_ line: String, at date: Date = Date()) -> String { "[\(date.formatted(clock))] \(line)" }

    private static let logger = Logger(subsystem: "io.github.creasybear.goose", category: "app")

    /// A failure worth finding later in Console (store opens and the like). Nonisolated, like `stamped`.
    static func diagnostic(_ line: String) {
        // Never forward error descriptions, paths or domain strings, even as private interpolation.
        let category = line.hasPrefix("source ") ? "source" : line.hasPrefix("rest mode") ? "rest mode" : "data"
        logger.error("Goose could not complete a \(category, privacy: .public) operation")
    }

    /// `AppChangelog.currentVersion`: the gate key for once-per-update work (the reject-archive replay).
    static var appVersion: String {
        let info = Bundle.main.infoDictionary
        return "\(info?["CFBundleShortVersionString"] as? String ?? "0")(\(info?["CFBundleVersion"] as? String ?? "0"))"
    }
}

/// Coordinates reminder toggles, wrist buzzes, and phone notification reconciliation through the shared
/// `GooseNotificationReconciler` (also called directly by widget intents when the host app is terminated).
@MainActor @Observable
final class GooseDoseReminders {
    static let shared = GooseDoseReminders(
        defaults: WidgetSnapshot.sharedDefaults(),
        appDefaults: .standard,
        migrateStandard: true
    )
    /// Multi-day scheduling window (today + next 6 biological days) so overnight suspension never drops tomorrow's reminder.
    static let horizonDays: Int64 = GooseNotificationReconciler.horizonDays
    /// Strictly below iOS's 64-pending-notification ceiling, leaving headroom for bedtime, inactivity and system requests.
    static let maxDoseNotifications = GooseNotificationReconciler.maxDoseNotifications
    static let maxBedtimeNotifications = GooseNotificationReconciler.maxBedtimeNotifications
    static let maxPendingNotifications = GooseNotificationReconciler.maxPendingNotifications
    typealias Kind = GooseReminderKind
    struct Row {
        let title: String
        let detail: String?
        let isOn: Bool
        let unavailable: String?
    }

    func row(_ kind: Kind, model: GooseAppModel) -> Row {
        var unavailable: String?
        var detail: String?
        if !Self.live(model) {
            unavailable = model.inSample ? GooseInSample.note : "Unavailable until your data is ready"
        } else {
            switch kind {
            case .calls, .doseBuzz, .lowBattery:
                detail = "While worn, outside quiet hours"
                if !enabled.contains(kind) && model.strap?.ble.canBuzzOnce != true {
                    unavailable = "Needs a connected WHOOP 5 or MG"
                }
            case .bedtime: detail = "45 minutes before your planned bedtime"
            case .inactivity: detail = "After 45 minutes of sitting during active hours"
            case .dose: detail = "Without names or amounts"
            }
        }
        return Row(title: kind.title, detail: detail, isOn: enabled.contains(kind), unavailable: unavailable)
    }

    static func requestIdentifier(_ kind: Kind, _ key: String) -> String {
        GooseNotificationReconciler.requestIdentifier(kind, key)
    }

    private let defaults: UserDefaults
    /// Live planner settings suite (production `UserDefaults.standard` / `model.pageSettings`, where `SleepPlannerView`
    /// writes `@AppStorage(SleepTarget.key)`), kept distinct from `defaults` (the shared App Group suite).
    private let appDefaults: UserDefaults?
    private let center: any GooseNotificationCenter
    private let ledger: GooseDeliveryLedger
    private(set) var enabled: Set<Kind> = []
    private(set) var problem: String?
    private(set) var asking = false
    @ObservationIgnored private var revision: UInt64 = 0
    @ObservationIgnored private var worker: Task<Void, Never>?
    @ObservationIgnored var subscriptionsChanged: ((Bool, Bool) -> Void)?
    @ObservationIgnored private var watching = false
    @ObservationIgnored private var commits: Task<Void, Never>?
    @ObservationIgnored private var ticker: Task<Void, Never>?

    init(defaults: UserDefaults = .standard,
         appDefaults: UserDefaults? = nil,
         center: any GooseNotificationCenter = SystemNotificationCenter(),
         migrateStandard: Bool = false) {
        if migrateStandard {
            GooseNotificationReconciler.migrateStandardDefaultsIfNeeded(into: defaults, from: appDefaults ?? .standard)
        }
        self.defaults = defaults
        self.appDefaults = appDefaults
        self.center = center
        self.ledger = GooseDeliveryLedger(defaults: defaults)
    }

    static func live(_ model: GooseAppModel) -> Bool {
        !model.inSample && !model.isFixtureLaunch && model.patientSeed == nil && model.consentAccepted &&
            model.arrival == .shell && !model.sources.safeMode &&
            model.sessionSnapshot().mode == .live && model.store.admission.acceptsLiveWork
    }

    func start(_ model: GooseAppModel) {
        guard !watching else { return }
        watching = true
        observe(model)
        commits = Task {
            for await _ in GooseStoreRevisions.shared.commits() { refresh(model) }
        }
    }

    private func observe(_ model: GooseAppModel) {
        withObservationTracking {
            _ = model.inSample
            _ = model.liveSourceGeneration
            _ = model.consentAccepted
            _ = model.arrival
            _ = model.bundleSerial
            _ = model.strap
        } onChange: {
            Task { @MainActor in self.observe(model) }
        }
        refresh(model)
    }

    func set(_ kind: Kind, on: Bool, model: GooseAppModel) async {
        guard Self.live(model), !asking else { return }
        let source = model.liveSourceGeneration, store = model.store
        let generation = store.admission.generation
        asking = true
        defer { asking = false }
        if on && kind.isWrist && model.strap?.ble.canBuzzOnce != true { return }
        if on && !kind.isWrist {
            let allowed = try? await center.requestAuthorization(options: [.alert, .sound])
            guard !Task.isCancelled, Self.live(model), source == model.liveSourceGeneration,
                  store === model.store, store.admission.isCurrent(generation) else { return }
            guard allowed == true else { problem = "Allow notifications in Settings to receive reminders."; return }
        }
        defaults.set(on, forKey: kind.key)
        refresh(model)
    }

    func refresh(_ model: GooseAppModel) {
        revision &+= 1
        guard Self.live(model) else {
            enabled = []
            ticker?.cancel()
            ticker = nil
            subscriptionsChanged?(false, false)
            return
        }
        enabled = Set(Kind.allCases.filter { defaults.bool(forKey: $0.key) })
        subscriptionsChanged?(true, enabled.contains(.calls))
        if enabled.subtracting([.calls]).isEmpty {
            ticker?.cancel()
            ticker = nil
        } else if ticker == nil {
            ticker = Task {
                while !Task.isCancelled {
                    do { try await Task.sleep(for: .seconds(60)) } catch { return }
                    refresh(model)
                }
            }
        }
        guard worker == nil else { return }
        worker = Task {
            defer { worker = nil }
            repeat {
                let requested = revision
                await reconcile(model, requested: requested)
                if requested == revision { break }
            } while !Task.isCancelled && Self.live(model)
        }
    }

    /// Runs a single reconciliation pass directly for deterministic verification without racing background sleeps.
    func reconcileNow(_ model: GooseAppModel) async {
        revision &+= 1
        guard Self.live(model) else {
            enabled = []
            return
        }
        enabled = Set(Kind.allCases.filter { defaults.bool(forKey: $0.key) })
        await reconcile(model, requested: revision)
    }

    /// One synchronous submission per live event. A refused alert must not follow the next strap.
    func buzz(_ kind: Kind, for event: String, strap: String, generation: UInt64, model: GooseAppModel) {
        guard Self.live(model), enabled.contains(kind), let link = model.strap else { return }
        let key = "goose.handled." + kind.rawValue
        let id = Self.requestIdentifier(kind, event)
        var handled = defaults.stringArray(forKey: key) ?? []
        guard !handled.contains(id) else { return }
        let outcome = link.ble.buzzOnce(reason: kind, source: strap, generation: generation, model: model)
        if outcome == .failed || outcome == .unavailable { problem = "The wrist alert could not be sent." }
        handled.append(id)
        defaults.set(Array(handled.suffix(128)), forKey: key)
    }

    private func reconcile(_ model: GooseAppModel, requested: UInt64) async {
        guard Self.live(model) else { return }
        let store = model.store, generation = store.admission.generation, committed = store.revisions.revision
        let source = model.liveSourceGeneration, clock = model.sessionSnapshot()
        let strap = model.strap?.ble.gatt.alarmStrapId
        let now = clock.epochSeconds, zone = PkZone.timeZone(clock.zone)
        let day = DoseDueSlots.logicalDay(nowSec: now, zone: zone)
        @MainActor func current() -> Bool {
            guard !Task.isCancelled, Self.live(model), revision == requested, source == model.liveSourceGeneration,
                  store === model.store, store.admission.isCurrent(generation), store.revisions.revision == committed else { return false }
            let read = model.sessionSnapshot()
            return read.zone == clock.zone && read.sessionRevision == clock.sessionRevision && read.logicalDayKey == clock.logicalDayKey
        }
        problem = nil
        if enabled.contains(.lowBattery), let strap, let link = model.strap, link.live.batteryIsOfThisLink,
           let charge = link.live.batteryPct, (0...100).contains(charge) {
            let key = Self.requestIdentifier(.lowBattery, strap)
            let decision = BatteryEstimator.criticalAlert(pct: Int(charge.rounded()), charging: link.live.charging,
                                                          alerted: defaults.bool(forKey: key))
            if decision.fire {
                let outcome = link.ble.buzzOnce(reason: .lowBattery, source: strap, generation: generation, model: model)
                if outcome == .failed || outcome == .unavailable { problem = "The wrist alert could not be sent." }
            }
            defaults.set(decision.newAlerted, forKey: key)
        }
        var plans: [GooseNotificationPlan] = []
        do {
            if enabled.contains(.dose) || enabled.contains(.doseBuzz) {
                let schedulesDose = enabled.contains(.dose)
                let (state, dosePlans) = try await model.readJournal { journal in
                    try await GooseNotificationReconciler.planDoseNotifications(
                        store: journal,
                        nowSec: now,
                        zone: zone,
                        includeUpcoming: schedulesDose
                    )
                }
                guard current(), state.dayIso == day.description else { return }
                for dose in state.due where !dose.alreadyLogged {
                    let at = dose.snoozedUntilSec ?? dose.dueAtSec
                    let event = "\(dose.slotKey)|\(at)"
                    if let strap, at <= now, DoseDueSlots.phase(dueAtSec: at, nowSec: now) == .due {
                        buzz(.doseBuzz, for: event, strap: strap, generation: generation, model: model)
                    }
                }
                if schedulesDose {
                    plans += dosePlans
                }
            }
            if enabled.contains(.bedtime) {
                // Single owner for `SleepTarget` scaling: read from the live planner's settings suite (`UserDefaults.standard`
                // / `model.pageSettings`, NOT the App Group suite), apply `SleepTarget.minutes(of:)` ONCE, and cache the
                // resulting scaled minutes into the shared App Group `defaults` so terminated-host widget reconciliation
                // computes identical wind-down timestamps without double-scaling.
                let targetDefaults = appDefaults ?? model.pageSettings
                let target = SleepTarget.chosen(in: targetDefaults)
                let bedtime = try await store.bedtime(on: day, timeZone: clock.zone, sleepTarget: target)
                guard current() else { return }
                let wakeMinute = store.chosenWakeMinute()
                let scaledNeedMinutes: Double?
                if let wakeMinute, (0..<1_440).contains(wakeMinute) {
                    scaledNeedMinutes = target.minutes(of: try await model.readTonightNeed().totalMinutes)
                    guard current() else { return }
                } else {
                    scaledNeedMinutes = nil
                }
                GooseNotificationReconciler.cacheBedtimeInputs(
                    wakeMinute: wakeMinute,
                    needMinutes: scaledNeedMinutes,
                    in: defaults
                )
                let bedtimePlans = try await model.readJournal { journal in
                    try await GooseNotificationReconciler.planBedtimeNotifications(
                        store: journal,
                        nowSec: now,
                        zone: zone,
                        todayBedtime: bedtime,
                        wakeMinute: wakeMinute,
                        needMinutes: scaledNeedMinutes
                    )
                }
                guard current() else { return }
                plans += bedtimePlans
            }
        } catch {
            guard current() else { return }
            problem = "The reminder plan could not be read."
            return
        }
        guard current() else { return }
        let shouldSchedulePhoneAlerts = enabled.contains(where: { !$0.isWrist })
        var motionReceipts: [String: (strap: String, key: String, state: SedentaryState)] = [:]
        if shouldSchedulePhoneAlerts, enabled.contains(.inactivity), let link = model.strap,
           let strap = link.ble.gatt.alarmStrapId, link.live.worn, plans.count < Self.maxPendingNotifications {
            let status = await center.authorizationStatus()
            guard current() else { return }
            if status == .authorized,
               let nudge = await postInactivity(model, strap: strap, now: Int(now), offset: clock.offsetSeconds),
               current(), link.ble.gatt.alarmStrapId == strap, link.live.worn {
                plans.append(nudge.plan)
                motionReceipts[nudge.plan.id] = nudge.receipt
            }
        }
        let capturedReceipts = motionReceipts
        let outcome = await GooseNotificationReconciler.applyPlans(
            plans,
            managedKinds: [.dose, .bedtime, .inactivity],
            shouldSchedule: shouldSchedulePhoneAlerts,
            nowSec: { model.sessionSnapshot().epochSeconds },
            center: center,
            ledger: ledger,
            maxPending: Self.maxPendingNotifications,
            isCurrent: current,
            isPlanStillWanted: { plan in
                guard let motion = capturedReceipts[plan.id] else { return true }
                return model.strap?.ble.gatt.alarmStrapId == motion.strap && model.strap?.live.worn == true
            },
            onAccepted: { plan in
                guard let receipt = capturedReceipts[plan.id] else { return }
                let state = receipt.state
                defaults.set(
                    [state.lastProcessedGravityTs, state.lastBuzzAt, state.lastBuzzedBoutStart, state.lastBuzzedBoutEnd],
                    forKey: receipt.key
                )
            }
        )
        guard current() else { return }
        switch outcome {
        case .notAuthorized:
            problem = "Allow notifications in Settings to receive reminders."
        case .scheduleFailed:
            problem = "A reminder could not be scheduled."
        case .readFailed:
            problem = "The reminder plan could not be read."
        case .reconciled, .disabled, .cancelledOrStale:
            break
        }
    }

    private func postInactivity(_ model: GooseAppModel, strap: String, now: Int, offset: Int) async -> (plan: GooseNotificationPlan, receipt: (strap: String, key: String, state: SedentaryState))? {
        let config = SedentaryConfig(enabled: true, notificationsMasterOn: true, quietHoursEnabled: true)
        let from = now - (config.thresholdMinutes + config.reNudgeMinutes) * 60
        let key = Self.requestIdentifier(.inactivity, strap)
        let saved = defaults.array(forKey: key) as? [Int] ?? []
        let state = saved.count == 4 ? SedentaryState(lastProcessedGravityTs: saved[0], lastBuzzAt: saved[1],
                                                     lastBuzzedBoutStart: saved[2], lastBuzzedBoutEnd: saved[3]) : .initial
        let decision = try? await model.readStrapStore { store -> SedentaryDecision? in
            let devices = try store.deviceRegistry.all()
            guard let id = devices.first(where: { $0.status == .active && $0.peripheralId == strap && GooseStrapLink.isPaired($0) })?.id else { return nil }
            let samples = try await store.gravitySamples(deviceId: id, from: from, to: now, limit: 100_000)
            return SedentaryDetector.evaluate(samples, state: state, config: config, worn: true, nowSec: now, tzOffsetSec: offset)
        }
        guard let decision, decision.shouldBuzz, let bout = decision.bout,
              (0...SedentaryDetector.maxGapS).contains(now - bout.end) else { return nil }
        let plan = GooseNotificationPlan(.inactivity, title: "Time to move", key: "\(strap)|\(bout.end)", at: Int64(now))
        return (plan, (strap, key, decision.nextState))
    }
}
