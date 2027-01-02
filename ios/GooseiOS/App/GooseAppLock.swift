import GooseAppState
import LocalAuthentication
import Observation
import SwiftUI
import UIKit

/// App lock: Goose opens with the phone's own screen lock, which is Face ID, Touch ID or the passcode. The twin of `PhoneAppLock.kt`.
///
/// Only the phone's own question lets anybody in again once Goose has been in the background. After a "no" the cover stays, with
/// "Unlock" to ask again. While Goose is not in front the cover is there too, so the list of open apps has no picture of a page.
///
/// A phone with no screen lock has nothing to ask for. Whoever took that lock away had to know it, and to shut Goose then would only
/// keep the user from their own data. The setting stays on, and asks again when the phone has a lock.
@MainActor
@Observable
final class GooseAppLock {
    private static let key = "goose.appLock"

    /// What the user chose. It is about their own data, so it holds while sample data shows too.
    private(set) var isOn: Bool
    /// The phone has a screen lock to ask for.
    private(set) var isAvailable: Bool
    /// Goose was left, and nobody has opened it since.
    private(set) var isLocked: Bool
    /// No page may be seen: Goose is locked, or not in front.
    private(set) var isCovered: Bool

    /// The phone's question was put since Goose was locked. It comes by itself once, and then only from "Unlock".
    @ObservationIgnored private var hasAsked = false
    @ObservationIgnored private var isAsking = false
    @ObservationIgnored private let defaults: UserDefaults
    @ObservationIgnored private let phoneHasLock: () -> Bool
    @ObservationIgnored private let ask: () async -> Bool

    init(defaults: UserDefaults, phoneHasLock: @escaping () -> Bool = GooseAppLock.phoneHasLock,
         ask: @escaping () async -> Bool = GooseAppLock.askThePhone) {
        self.defaults = defaults
        self.phoneHasLock = phoneHasLock
        self.ask = ask
        let isOn = defaults.bool(forKey: Self.key), hasLock = phoneHasLock()
        self.isOn = isOn
        isAvailable = hasLock
        isLocked = isOn && hasLock
        isCovered = isOn && hasLock
    }

    /// The switch on Settings.
    func turn(on: Bool) {
        guard !isLocked, !on || isAvailable else { return }
        isOn = on
        defaults.set(on, forKey: Self.key)
    }

    func phaseChanged(_ phase: ScenePhase) {
        isAvailable = phoneHasLock()
        switch phase {
        case .background:
            if isOn, isAvailable {
                isLocked = true
                hasAsked = false
            }
            isCovered = isOn
        case .inactive:
            // Also while the phone asks: the pages stay away until the answer.
            isCovered = isOn
        case .active:
            // The phone's lock was taken away since.
            if !isAvailable { isLocked = false }
            isCovered = isLocked
            if isLocked, !hasAsked { Task { await unlock() } }
        @unknown default:
            break
        }
    }

    /// Puts the phone's question. Only a yes opens Goose.
    func unlock() async {
        guard isLocked, !isAsking else { return }
        isAsking = true
        hasAsked = true
        let isTheirs = await ask()
        isAsking = false
        guard isTheirs else { return }
        isLocked = false
        isCovered = false
    }

    nonisolated static func phoneHasLock() -> Bool { LAContext().canEvaluatePolicy(.deviceOwnerAuthentication, error: nil) }

    nonisolated static func askThePhone() async -> Bool {
        (try? await LAContext().evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "Open Goose")) ?? false
    }
}

/// Goose's pages under the lock. The cover is a window of its own, because an open sheet stands over every view of the page below it.
/// What was typed stays where it is.
struct GooseLockedRoot<Pages: View>: View {
    let lock: GooseAppLock
    @ViewBuilder let pages: () -> Pages

    @Environment(\.scenePhase) private var phase
    @State private var window = GooseLockWindow()

    var body: some View {
        pages()
            // From the first frame, before there is a window to cover it.
            .opacity(lock.isCovered ? 0 : 1)
            .accessibilityHidden(lock.isCovered)
            .environment(lock)
            .onChange(of: phase, initial: true) { _, now in lock.phaseChanged(now) }
            .onChange(of: lock.isCovered, initial: true) { _, isCovered in window.show(isCovered ? lock : nil) }
    }
}

@MainActor
private final class GooseLockWindow {
    private var window: UIWindow?

    func show(_ lock: GooseAppLock?) {
        guard let lock else {
            window?.isHidden = true
            window = nil
            return
        }
        guard window == nil,
              let scene = UIApplication.shared.connectedScenes.lazy.compactMap({ $0 as? UIWindowScene }).first else { return }
        let cover = UIWindow(windowScene: scene)
        cover.windowLevel = .alert + 1
        cover.overrideUserInterfaceStyle = .dark
        cover.rootViewController = UIHostingController(rootView: GooseLockCover(lock: lock))
        // It takes the keyboard from the page below as well.
        cover.makeKeyAndVisible()
        window = cover
    }
}

/// Black, and "Unlock" while Goose is locked.
private struct GooseLockCover: View {
    let lock: GooseAppLock

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if lock.isLocked {
                GooseButton(GooseAction(label: "Unlock") { Task { await lock.unlock() } }, kind: .main)
                    .padding(.horizontal, GooseSpacing.pageMargin)
                    .accessibilityIdentifier("appLock.unlock")
            }
        }
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
    }
}
