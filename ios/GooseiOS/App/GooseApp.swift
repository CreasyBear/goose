import SwiftUI

@main
struct GooseApp: App {
    /// Reads settings only; stores, atlases and snapshots load off the main actor in `start()`, and Bluetooth waits
    /// for the owner (or a strap paired before). The source rows on Setup and More get their live services here, once.
    @UIApplicationDelegateAdaptor(GooseAppDelegate.self) private var delegate
    @State private var model = GooseAppDelegate.model
    @State private var lock = GooseAppLock(defaults: GooseAppDelegate.model.prefsStore.defaults)
    @Environment(\.scenePhase) private var scenePhase
    @State private var latestPhase: ScenePhase?

    var body: some Scene {
        WindowGroup {
            GooseLockedRoot(lock: lock) {
                GooseRootView()
                    .environment(model)
                    .environment(\.gooseSourceServices, .live(model))
                    .task(id: lock.isLocked) {
                        guard !lock.isLocked else { return }
                        await model.start()
                        guard !Task.isCancelled, !lock.isLocked else { return }
                        // The task can capture .inactive before the scene becomes active during
                        // startup. Replaying it would hold back the first score commit until resume.
                        model.scenePhaseChanged(latestPhase ?? scenePhase)
                    }
            }
            .onOpenURL { url in
                guard !model.isFixtureLaunch, model.patientSeed == nil else { return }
                model.launchLinks.accept(url)
            }
        }
        .onChange(of: scenePhase) { _, phase in
            latestPhase = phase
            if phase != .active || !lock.isLocked { model.scenePhaseChanged(phase) }
            if phase == .active, !lock.isLocked, model.patientSeed == nil, model.sources.optionalLiveWorkAllowed {
                model.sources.strap?.resumeSourceIntake()
                Task { await model.sources.strap?.ble.bootstrapStore() }
            }
        }
    }
}

/// The app's pages, on the settings of the data they show.
///
/// While sample data opens or closes there are no pages. They stand up new on the other data, at the Today tab. So nothing that was
/// typed, opened or read on one side can be saved on the other, and no page has to look out for the change.
struct GooseRootView: View {
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        if model.isSwitchingSample || model.sampleProblem != nil {
            GooseSampleOpeningView()
        } else {
            GooseArrivalView()
                // Every `@AppStorage` below reads and writes these: the user's own settings, or the sample's.
                .defaultAppStorage(model.pageSettings)
        }
    }
}

/// `Loading sample data`, until the sample is filled, or why it did not open and what to do.
struct GooseSampleOpeningView: View {
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        let theme = model.theme
        ZStack {
            theme.void.ignoresSafeArea()
            if let problem = model.sampleProblem {
                GooseSettingsPage(header: GooseHeader(title: GooseSampleWords.title), card: {
                    GooseCard(title: GooseSampleWords.notOpened, lines: [problem, GooseSampleWords.ownIsSafe], buttons: buttons)
                }, sections: [])
            } else if model.prefs.demoMode || model.demoForcedByLaunch {
                GooseText(GooseSampleWords.loading, role: .body)
                    .accessibilityIdentifier("sample.loading")
            }
        }
        .environment(\.gooseTheme, theme)
        .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
        .preferredColorScheme(.dark)
    }

    private var buttons: [GooseSheetButton] {
        [GooseSheetButton(action: GooseAction(label: GooseSampleWords.goToOwn) { model.dismissSampleProblem() }, kind: .secondary),
         GooseSheetButton(action: GooseAction(label: "Try again") {
             model.dismissSampleProblem()
             model.enterSample()
         }, kind: .main)]
    }
}

enum GooseSampleWords {
    static let title = "Sample data"
    static let loading = "Loading sample data"
    static let notOpened = "Sample data did not open"
    static let ownIsSafe = "Your own data is as it was."
    static let goToOwn = "Go to your data"

    /// Never the text of the error, which is for the log.
    static func why(_ error: any Error) -> String {
        GooseSourceFailure.of(error, while: .importing) == .noSpace ? GooseSourceFailure.noSpace.message : "Goose could not fill it."
    }
}
