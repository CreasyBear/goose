import UIKit
import MetricKit
@preconcurrency import CallKit
@preconcurrency import UserNotifications

@MainActor
final class GooseAppDelegate: NSObject, UIApplicationDelegate {
    /// SwiftUI and headless restoration use the same strap link and central.
    static let model = GooseAppModel()

    func application(_ application: UIApplication,
                     supportedInterfaceOrientationsFor window: UIWindow?) -> UIInterfaceOrientationMask {
        GooseInstrumentOrientation.mask(for: window)
    }

    private var calls: CXCallObserver?
    private let crashes = GooseCrashReports()
    private var launchMarker: GooseLaunchMarker?
    private var observingCrashes = false
    private var observers: [NSObjectProtocol] = []

    func application(_ application: UIApplication, didFinishLaunchingWithOptions options: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        let model = Self.model
        // A golden-fixture or seeded-patient launch runs isolated from Bluetooth hardware.
        if model.isFixtureLaunch || model.patientSeed != nil { return true }
        if !model.inSample, model.consentAccepted, let folder = try? SafeModeDiagnosticsStore.diagnosticsDirectory() {
            launchMarker = GooseLaunchMarker(folder: folder)
            try? launchMarker?.begin()
        }
        let alerts = GooseDoseReminders.shared
        UNUserNotificationCenter.current().delegate = self
        alerts.subscriptionsChanged = { [weak self] live, calls in
            guard let self else { return }
            self.listenForCalls(calls)
            guard self.observingCrashes != live else { return }
            self.observingCrashes = live
            if live { MXMetricManager.shared.add(self.crashes) }
            else { MXMetricManager.shared.remove(self.crashes) }
        }
        alerts.start(model)
        for name in [UIApplication.didBecomeActiveNotification, UIApplication.significantTimeChangeNotification,
                     Notification.Name.NSSystemTimeZoneDidChange] {
            observers.append(NotificationCenter.default.addObserver(forName: name, object: nil, queue: .main) { [weak self] _ in
                Task { @MainActor in
                    if name == UIApplication.didBecomeActiveNotification {
                        self?.launchMarker?.settled()
                        self?.launchMarker = nil
                        if model.sources.optionalLiveWorkAllowed { await model.finishStrapReleases() }
                    }
                    alerts.refresh(model)
                }
            })
        }
        let restoration = options?[.bluetoothCentrals] as? [String]
        if !model.inSample, model.consentAccepted, !model.sources.safeMode,
           model.hasPendingStrapRelease || Self.shouldBootstrap(restorationIDs: restoration, hasPairedStrap: GooseStrapLink.hasPairedStrap) {
            Task {
                // Headless Bluetooth restoration has no scene to start the presence probe.
                model.sources.refreshDataPresence()
                await model.settlePresence()
                guard model.sources.optionalLiveWorkAllowed else { return }
                if model.hasPendingStrapRelease { await model.finishStrapReleases() }
                if !model.hasPendingStrapRelease, model.sources.optionalLiveWorkAllowed,
                   !BleCentralSession.disconnectedByUser, model.strap == nil {
                    model.connectStrap(byUser: false)
                }
            }
        }
        return true
    }

    private func listenForCalls(_ on: Bool) {
        if on, calls == nil {
            let observer = CXCallObserver()
            calls = observer
            observer.setDelegate(self, queue: .main)
        } else if !on {
            calls?.setDelegate(nil, queue: nil)
            calls = nil
        }
    }

    static func shouldBootstrap(restorationIDs: [String]?, hasPairedStrap: Bool) -> Bool {
        hasPairedStrap || restorationIDs?.contains(BLEManager.restoreID) == true
    }
}

/// An interruption is not proof of a crash. Write a constant summary only if launch never settled.
struct GooseLaunchMarker {
    let folder: URL
    private var marker: URL { folder.appendingPathComponent(".starting") }
    func begin() throws {
        if FileManager.default.fileExists(atPath: marker.path) {
            try Data("Previous launch interrupted".utf8).write(to: folder.appendingPathComponent("launch.log"),
                                                              options: [.atomic, .completeFileProtection])
        }
        try Data().write(to: marker, options: [.atomic, .completeFileProtection])
    }
    func settled() { try? FileManager.default.removeItem(at: marker) }
}

extension GooseAppDelegate: CXCallObserverDelegate, UNUserNotificationCenterDelegate {
    nonisolated func callObserver(_ callObserver: CXCallObserver, callChanged call: CXCall) {
        // The delegate was explicitly registered on the main queue. Do not enqueue a second, stale call event.
        MainActor.assumeIsolated {
            let model = Self.model
            guard calls === callObserver, GooseDoseReminders.live(model), GooseDoseReminders.shared.enabled.contains(.calls),
                  !call.isOutgoing, !call.hasConnected, !call.hasEnded, !call.isOnHold,
                  let link = model.strap, let strap = link.ble.gatt.alarmStrapId else { return }
            GooseDoseReminders.shared.buzz(.calls, for: call.uuid.uuidString, strap: strap,
                                           generation: model.store.admission.generation, model: model)
        }
    }

    nonisolated func userNotificationCenter(_ center: UNUserNotificationCenter, willPresent notification: UNNotification) async
        -> UNNotificationPresentationOptions {
        let id = notification.request.identifier
        return await MainActor.run {
            guard GooseDoseReminders.live(Self.model),
                  GooseDoseReminders.shared.enabled.contains(where: { id.hasPrefix($0.key + ".") }) else { return [] }
            return [.banner, .sound]
        }
    }
}

/// Four rotating summaries alongside the launch marker. Payloads, stacks and messages stay out of files.
private final class GooseCrashReports: NSObject, MXMetricManagerSubscriber {
    func didReceive(_ payloads: [MXDiagnosticPayload]) {
        let count = payloads.reduce(0) { $0 + ($1.crashDiagnostics?.count ?? 0) }
        guard count > 0 else { return }
        Task { @MainActor in
            guard GooseDoseReminders.live(GooseAppDelegate.model), let folder = try? SafeModeDiagnosticsStore.diagnosticsDirectory() else { return }
            let defaults = UserDefaults.standard, key = "goose.crash.slot"
            let slot = defaults.integer(forKey: key) % 4
            let url = folder.appendingPathComponent("goose-\(slot).crash")
            do {
                try Data("System crash reports received · \(count)".utf8).write(to: url, options: [.atomic, .completeFileProtection])
                defaults.set((slot + 1) % 4, forKey: key)
            } catch { GooseHost.diagnostic("diagnostics") }
        }
    }
}
