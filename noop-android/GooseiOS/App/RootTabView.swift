import Combine
import GooseAppState
import GooseBiohack
import struct GooseScreenInterfaces.GooseLaunchAdmission
import SwiftUI
import UIKit

/// Goose's four-door shell: `Today | Journal | Trends | More`, one `NavigationStack` per door, all bound to the one
/// history in `GooseNavigator`. Value links push `GooseRoute`s onto it, pushed pages hide the dock, and tapping the lit
/// door again pops it to its root. The detached `+` capture FAB sits above the dock on all four root doors. Every surface
/// is on the void from `gooseTheme`.
struct RootTabView: View {
    enum Tab: String, CaseIterable, Identifiable {
        case today = "Today", journal = "Journal", trends = "Trends", more = "More"
        var id: Self { self }
        var symbol: String {
            switch self {
            case .today: "house"
            case .journal: "book.closed"
            case .trends: "chart.line.uptrend.xyaxis"
            case .more: "line.3.horizontal"
            }
        }
        var accessibilityId: String { "tab.\(rawValue.lowercased())" }
        /// All four root doors carry the detached circular white `+` capture FAB (hidden on pushed routes and modals).
        var hostsCapture: Bool { true }
    }

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseAppLock.self) private var appLock: GooseAppLock?
    @Environment(\.gooseSourceServices) private var sourceServices
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.locale) private var locale
    @Environment(\.calendar) private var calendar
    @Environment(\.timeZone) private var timeZone
    @State private var navigator = GooseNavigator()
    @State private var notices = GooseNoticeBoard()
    /// The notice of the last write that left a receipt.
    @State private var receiptNotice: String?
    @State private var strapNow = GooseStrapNow()
    /// The vials chosen for the doses that are due, one choice for Today and Journal.
    @State private var dueChoices = GooseDueChoices()
    /// Low Power Mode, read here, kept current from the system's power-state notification, and read again on every
    /// return to the foreground (a notification posted while the app was suspended may never arrive).
    @State private var lowPowerMode = ProcessInfo.processInfo.isLowPowerModeEnabled
    /// How often the phone was unlocked under the app. An entry that is held lies in a file that opens only then.
    @State private var unlocks = 0
    /// The app stopped inside a restore, and the start put the old data back. It is said once.
    @State private var restoreTakenBack = false

    @MainActor
    init(selectedTab: Tab = .today) {
        let nav = GooseNavigator()
        nav.select(selectedTab)
        _navigator = State(initialValue: nav)
    }

    /// Where sample data is turned off, for the mark that every page's header has (`gooseSampleData`). The second tap closes what was
    /// left open over More, where the switch stands, as `GooseStrapNow.open` does.
    private var openSampleData: (() -> Void)? {
        guard model.inSample else { return nil }
        return {
            navigator.select(.more)
            navigator.select(.more)
        }
    }

    var body: some View {
        let theme = model.theme
        let pending = model.launchLinks.pending(linkAdmission, source: model.liveSourceGeneration)
        doors(theme)
        .overlay { notice(theme) }
        .onChange(of: model.receipts.last?.id) { showReceipt() }
        .onAppear { if model.takeStrapPageAfterSetup() { navigator.open(.strapHubAndDevices) } }
        .task(id: pending) {
            guard let pending else { return }
            model.launchLinks.open(pending, current: linkAdmission, model: model, navigator: navigator)
        }
        // Its time runs on under a sheet and behind another page.
        .task(id: notices.notice?.id) {
            guard let shown = notices.notice else { return }
            let remaining = shown.until - SheetSpec.uptimeMs
            if remaining > 0 {
                do { try await Task.sleep(for: .milliseconds(remaining)) }
                catch { return }
            }
            notices.expire(shown.id)
        }
        .onChange(of: model.strap.map { ObjectIdentifier($0) }, initial: true) { strapNow.follow(model.strap) }
        .task(id: "\(model.mode.rawValue)|\(model.liveSourceGeneration)|\(model.bundleSerial)") { await strapNow.lookUp(model) }
        .onChange(of: model.inSample, initial: true) { strapNow.sample = model.inSample }
        .onChange(of: model.mode, initial: true) {
            dueChoices = GooseDueChoices()
            if let shown = notices.notice { notices.clear(shown.id) }
        }
        // The workout that ran when the app stopped, and again when another store took the place of this one.
        .task(id: "\(model.mode.rawValue)|\(model.liveSourceGeneration)") { await model.runningWorkout.restore(again: true) }
        // An unsaved dose entry the system closed the app on comes back on its own sheet, once the journal is open to take it.
        .onReceive(NotificationCenter.default.publisher(for: UIApplication.protectedDataDidBecomeAvailableNotification)) { _ in unlocks += 1 }
        .task(id: "\(String(describing: model.localDataStatus))|\(unlocks)") {
            guard navigator.modal == nil, !model.isFixtureLaunch, model.mode == .demo || model.hasAnyLocalData != nil,
                  let request = QuickLogHeldDraft.takeRequest(source: model.mode, now: model.sessionNow()) else { return }
            navigator.modal = .capture(request)
        }
        .background(theme.void.ignoresSafeArea())
        .task(id: model.bundleSerial) { if !model.inSample { restoreTakenBack = GooseArchiveRestore.wasTakenBack() } }
        // Under whatever sheet stands there first.
        .sheet(isPresented: Binding(get: { restoreTakenBack && navigator.modal == nil }, set: { if !$0 { takenBackWasRead() } })) {
            GooseSheet(title: GooseFormatter.restoreTakenBackTitle, dismiss: takenBackWasRead) {
                GooseText(GooseFormatter.restoreTakenBack, role: .body)
            } footer: {
                GooseSheetFooter(lines: [], buttons: [GooseSheetButton(action: GooseAction(label: "OK", run: takenBackWasRead), kind: .main)])
            }
            .environment(\.gooseTheme, theme)
            .preferredColorScheme(.dark)
        }
        .environment(\.gooseTheme, theme)
        .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
        .environment(\.gooseLowPowerMode, lowPowerMode)
        .environment(navigator)
        .environment(notices)
        .environment(strapNow)
        .environment(dueChoices)
        .environment(\.gooseSampleData, openSampleData)
        // Posted on any thread; read on the main queue, where the view's state lives.
        .onReceive(NotificationCenter.default.publisher(for: .NSProcessInfoPowerStateDidChange).receive(on: DispatchQueue.main)) { _ in
            lowPowerMode = ProcessInfo.processInfo.isLowPowerModeEnabled
        }
        .onChange(of: scenePhase) { _, phase in
            if phase == .active { lowPowerMode = ProcessInfo.processInfo.isLowPowerModeEnabled }
        }
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
        .preferredColorScheme(.dark)
        // M:323 date retention: switching tabs preserves the selected biological date and Journal's sticky segment;
        // `model.leavePage()` is reserved for explicit resets rather than routine door switches.
    }

    private var linkAdmission: GooseLaunchAdmission {
        GooseLaunchAdmission(
            generation: model.store.admission.generation,
            live: !model.inSample && !model.isSwitchingSample && model.arrival == .shell &&
                !model.isFixtureLaunch && model.patientSeed == nil && model.store.admission.acceptsLiveWork,
            consent: model.consentAccepted,
            unlocked: appLock?.isCovered != true && scenePhase == .active,
            unobstructed: navigator.modal == nil && !restoreTakenBack
        )
    }

    private func takenBackWasRead() {
        restoreTakenBack = false
        GooseArchiveRestore.takenBackWasRead()
    }

    /// What just happened, 16 above the dock, or 24 above the bottom of the screen where there is none. `GooseNotice` brings
    /// the 16 under it. Under a sheet it waits, and the keyboard lifts it.
    @ViewBuilder private func notice(_ theme: GooseSwiftUITheme) -> some View {
        let hasDock = navigator.chrome.showsDock
        ZStack {
            if let shown = notices.notice, navigator.modal == nil {
                VStack(spacing: 0) {
                    Spacer(minLength: 0)
                    GooseNotice(title: shown.title, detail: shown.detail, undo: shown.undo.map { _ in
                        GooseAction(label: "Undo", spoken: "Undo, \(shown.title)") { notices.undo() }
                    }, gone: { notices.expire(shown.id) })
                    .id(shown.id)
                    if hasDock {
                        Color.clear.frame(height: GooseDock.top).allowsHitTesting(false)
                    } else {
                        theme.color(.page).frame(height: GooseDock.bottom - GooseSpacing.s16)
                    }
                }
                .transition(.opacity)
            }
        }
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .ignoresSafeArea(.container, edges: .bottom)
        .animation(GooseMotion.animation(GooseMotionTokens.coreFade, reduceMotion: reduceMotion), value: notices.notice?.id)
    }

    /// The last write that can be taken back, as a notice. A due card says itself what it took, with what is left in each vial.
    private func showReceipt() {
        guard let receipt = model.receipts.last, receipt.source == model.mode,
              !model.inlineUndoReceiptIds.contains(receipt.id),
              let until = Self.undoDeadlineMs(for: receipt) else {
            if let receiptNotice { notices.clear(receiptNotice) }
            receiptNotice = nil
            return
        }
        receiptNotice = receipt.id
        notices.show(id: receipt.id, title: Self.words(for: receipt), detail: Self.isListed(receipt) ? GooseFormatter.withUndo([]) : nil,
                     until: until) { await takeBack(receipt) }
    }

    /// A receipt for a skip or a delete says so itself.
    static func words(for receipt: GooseUndoReceipt) -> String {
        receipt.skippedSlotKey != nil || receipt.deletedOperationId != nil || receipt.mealRemovalId != nil
            || !receipt.deletedNight.isEmpty ? receipt.label : GooseFormatter.doseLogged(receipt.label)
    }

    /// Whether it stands in "Can be undone" too. What the strap's store keeps does not yet, but for a removed meal.
    private static func isListed(_ receipt: GooseUndoReceipt) -> Bool {
        receipt.workoutStartTs == nil && receipt.mealId == nil && receipt.deletedNight.isEmpty
    }

    /// The same notice after its Undo, with no button. What a deleted thing was called is not in its receipt.
    private static func undone(_ receipt: GooseUndoReceipt) -> String {
        if receipt.deletedOperationId != nil || receipt.mealRemovalId != nil || !receipt.deletedNight.isEmpty { return GooseFormatter.undone(deleted: "") }
        if receipt.skippedSlotKey != nil { return GooseFormatter.undone(due: [""]) }
        let isDose = receipt.workoutStartTs == nil && receipt.mealId == nil
        return GooseFormatter.undone(added: receipt.stackDoseIds.isEmpty ? [receipt.label] : receipt.stackDoseIds, areDoses: isDose)
    }

    private func takeBack(_ receipt: GooseUndoReceipt) async -> String? {
        // The journal takes one write at a time. An Undo tapped while another one runs waits for it, so the 5 seconds of the
        // notice are not held against it.
        while model.writing {
            do { try await Task.sleep(for: .milliseconds(50)) }
            catch { return nil }
        }
        guard let write = model.undo(receipt, within: GooseAppModel.undoWindow) else { return nil }
        switch await write.value {
        case .saved:
            notices.show(title: Self.undone(receipt))
            return nil
        case .failed(let message), .partial(let message): return message
        }
    }

    /// The dock at the foot of the screen, with the fade over the page behind it. The keyboard covers it and never lifts it.
    private var dock: some View {
        let context = GooseCaptureContext.resolve(tab: navigator.tab, segment: navigator.journalSegment, model: model)
            ?? GooseCaptureContext.resolve(tab: .today, segment: navigator.journalSegment, model: model)
        let label = switch (navigator.tab, navigator.journalSegment) {
        case (.journal, .food): "Log meal"
        case (.journal, _): "Log dose"
        default: "Log dose, meal or activity"
        }
        // The add button is off until the day on screen has loaded, and says which day it logs to when that is not today.
        let add = GooseAction(label: label, spoken: context?.spokenDay.map { "\(label), \($0)" },
                              enabled: context?.request != nil && !model.writing) {
            guard navigator.chrome.showsCaptureBar else { return }
            navigator.modal = context?.request.map(GooseShellModal.capture)
        }
        let addValue = context?.spokenDay.map { "On \($0)" } ?? GooseCaptureContext.presentBadge
        return VStack(spacing: 0) {
            Spacer(minLength: 0)
            GooseDock(selected: Self.dockTab(navigator.tab), select: { navigator.select(Self.door($0)) }, add: add, addValue: addValue)
                .padding(.horizontal, GooseDock.side)
                .frame(maxWidth: GoosePageSize.column)
                .padding(.bottom, GooseDock.bottom)
        }
        .frame(maxWidth: .infinity)
        .background(alignment: .bottom) { GooseDockFade() }
        .ignoresSafeArea(edges: .bottom)
    }

    private static func dockTab(_ tab: Tab) -> GooseDockTab {
        switch tab {
        case .today: .today
        case .journal: .journal
        case .trends: .trends
        case .more: .more
        }
    }

    private static func door(_ tab: GooseDockTab) -> Tab {
        switch tab {
        case .today: .today
        case .journal: .journal
        case .trends: .trends
        case .more: .more
        }
    }

    /// When the notice of a receipt goes, 5 seconds after it on the monotonic `SheetSpec.uptimeMs`. Nil when it is too late.
    static func undoDeadlineMs(for receipt: GooseUndoReceipt, uptimeMs: Int64 = SheetSpec.uptimeMs) -> Int64? {
        let remainingMs = min(5_000, (receipt.uptimeMs + 5_000) - uptimeMs)
        guard remainingMs > 0 else { return nil }
        return uptimeMs + remainingMs
    }

    /// The same, from the time of day it was made.
    static func undoDeadlineMs(for receiptAt: Date, now: Date,
                               uptimeMs: Int64 = SheetSpec.uptimeMs) -> Int64? {
        let remainingSec = receiptAt.addingTimeInterval(GooseDueRules.undoWindow).timeIntervalSince(now)
        guard remainingSec > 0 else { return nil }
        let remainingMs = min(5_000, max(0, Int64((remainingSec * 1_000).rounded(.down))))
        guard remainingMs > 0 else { return nil }
        return uptimeMs + remainingMs
    }

    private func doorEnvironment(_ theme: GooseSwiftUITheme) -> GooseDoorEnvironment {
        GooseDoorEnvironment(
            model: model,
            appLock: appLock,
            navigator: navigator,
            notices: notices,
            strapNow: strapNow,
            dueChoices: dueChoices,
            sourceServices: sourceServices,
            openSampleData: openSampleData,
            theme: theme,
            numeralStyle: model.prefs.numeralStyle,
            lowPowerMode: lowPowerMode,
            scenePhase: scenePhase,
            dynamicTypeSize: min(dynamicTypeSize, GooseFonts.maxDynamicTypeSize),
            locale: locale,
            calendar: calendar,
            timeZone: timeZone,
            pageSettings: model.pageSettings
        )
    }

    private func doors(_ theme: GooseSwiftUITheme) -> some View {
        ZStack {
            GooseSingleDoorHost(selected: navigator.tab, context: doorEnvironment(theme))
                .ignoresSafeArea(.container)
        }
        .overlay {
            if navigator.chrome.showsDock { dock }
        }
        // The shell's one modal host. Derived bindings keep `.sheet` and `.fullScreenCover` mutually exclusive from
        // `navigator.modal` so dismissing or switching never leaks or leaves the capture orb hidden.
        .sheet(item: sheetModalBinding(navigator: navigator)) { modal in
            modalContent(modal, theme: theme)
        }
        #if os(iOS)
        .fullScreenCover(item: fullScreenModalBinding(navigator: navigator)) { modal in
            modalContent(modal, theme: theme)
        }
        #endif
        .tint(theme.color(.contentPrimary))
    }

    private func sheetModalBinding(navigator: GooseNavigator) -> Binding<GooseShellModal?> {
        Binding(
            get: {
                guard let modal = navigator.modal, !modal.isFullScreen else { return nil }
                return modal
            },
            set: { next in
                if next != nil || navigator.modal?.isFullScreen == false {
                    navigator.modal = next
                }
            }
        )
    }

    private func fullScreenModalBinding(navigator: GooseNavigator) -> Binding<GooseShellModal?> {
        Binding(
            get: {
                guard let modal = navigator.modal, modal.isFullScreen else { return nil }
                return modal
            },
            set: { next in
                if next != nil || navigator.modal?.isFullScreen == true {
                    navigator.modal = next
                }
            }
        )
    }

    @ViewBuilder
    private func modalContent(_ modal: GooseShellModal, theme: GooseSwiftUITheme) -> some View {
        Group {
            switch modal {
            case .capture(let request): GooseCaptureSheet(request: request, now: model.sessionNow())
            case .calendar(let scope): GooseCalendarSheet(scope: scope)
            case .pocketPond: PocketPondSheet()
            case .schedule(let start): ProgramEditorHost(start: start)
            case .timelineCutoff:
                if let context = navigator.timelineCutoff {
                    GooseTimelineCutoffDrawerSheet(
                        timeline: context.timeline,
                        cutoff: Binding(
                            get: { navigator.timelineCutoff?.cutoff ?? context.cutoff },
                            set: { navigator.timelineCutoff?.cutoff = $0 }
                        )
                    )
                }
            case .rrTransport:
                if let context = navigator.rrTransport {
                    GooseRRTransportDrawerSheet(context: context)
                }
            case .conciergeComposer(let target):
                QuickNoteSheetHost(target: target ?? .present(model.mode))
            }
        }
        .environment(model)
        .environment(navigator)
        .environment(notices)
        .environment(strapNow)
        .environment(dueChoices)
        .environment(\.gooseSampleData, openSampleData)
        .environment(\.gooseTheme, theme)
        .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
        .environment(\.gooseLowPowerMode, lowPowerMode)
        .preferredColorScheme(.dark)
    }
}

private struct TabRoot: View {
    let tab: RootTabView.Tab
    let navigator: GooseNavigator

    var body: some View {
        switch tab {
        case .today: TodayScreen()
        case .journal:
            JournalScreen(segment: Binding(get: { navigator.journalSegment }, set: { navigator.selectJournal($0) }))
        case .trends: TrendsScreen()
        case .more: MoreScreen()
        }
    }
}

/// Live shell environment forwarded across the `UIHostingController` boundary into each hosted door.
private struct GooseDoorEnvironment {
    let model: GooseAppModel
    let appLock: GooseAppLock?
    let navigator: GooseNavigator
    let notices: GooseNoticeBoard
    let strapNow: GooseStrapNow
    let dueChoices: GooseDueChoices
    let sourceServices: GooseSourceServices
    let openSampleData: (() -> Void)?
    let theme: GooseSwiftUITheme
    let numeralStyle: GooseNumeralStyle
    let lowPowerMode: Bool
    let scenePhase: ScenePhase
    let dynamicTypeSize: DynamicTypeSize
    let locale: Locale
    let calendar: Calendar
    let timeZone: TimeZone
    let pageSettings: UserDefaults
}

private struct GooseOptionalAppLockModifier: ViewModifier {
    let appLock: GooseAppLock?

    func body(content: Content) -> some View {
        if let appLock {
            content.environment(appLock)
        } else {
            content
        }
    }
}

private struct GooseHostedDoor: View {
    let tab: RootTabView.Tab
    let active: Bool
    let context: GooseDoorEnvironment

    var body: some View {
        NavigationStack(path: context.navigator.path(for: tab)) {
            TabRoot(tab: tab, navigator: context.navigator)
                // Registered on each stack's root, above Journal's segment switch, so a route always has its page.
                .navigationDestination(for: GooseRoute.self) { route in
                    switch route {
                    case .mealEdit, .dietPlan:
                        GooseRouteDestination(route: route)
                            .modifier(GooseJournalEditorHold(visible: tab == .journal))
                    default:
                        GooseRouteDestination(route: route)
                    }
                }
                // A compound, or one dose of it, from any tab.
                .navigationDestination(for: DoseRoute.self) { DoseDetailScreen(compoundId: $0.compoundId, doseId: $0.doseId) }
                // Both Calendar and a compound's own history can open an exact record.
                .navigationDestination(for: DoseHistoryRoute.self) { route in
                    switch route {
                    case .list(let compound, let source) where source == DoseHistory.Source(context.model):
                        DoseHistoryPage(compoundId: compound, routeSource: source)
                    case .record(let compound, let selection) where selection.source == DoseHistory.Source(context.model):
                        DoseDetailScreen(compoundId: compound, historySelection: selection)
                    default:
                        GooseText(GooseMissing.notLoaded.text, role: .body)
                    }
                }
                // The compounds, from any tab.
                .supplyRoutes()
                .navigationDestination(for: VialsRoute.self) { _ in VialsPage() }
        }
        // Retained inactive doors stay detached from the window while keeping their scroll/path in memory and pausing clocks.
        .environment(context.model)
        .modifier(GooseOptionalAppLockModifier(appLock: context.appLock))
        .environment(context.navigator)
        .environment(context.notices)
        .environment(context.strapNow)
        .environment(context.dueChoices)
        .environment(\.gooseSourceServices, context.sourceServices)
        .environment(\.gooseSampleData, context.openSampleData)
        .environment(\.gooseTheme, context.theme)
        .environment(\.gooseNumeralStyle, context.numeralStyle)
        .environment(\.gooseLowPowerMode, context.lowPowerMode)
        .environment(\.gooseDoorIsActive, active)
        .environment(\.scenePhase, context.scenePhase)
        .environment(\.dynamicTypeSize, context.dynamicTypeSize)
        .environment(\.locale, context.locale)
        .environment(\.calendar, context.calendar)
        .environment(\.timeZone, context.timeZone)
        .defaultAppStorage(context.pageSettings)
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
        .tint(context.theme.color(.contentPrimary))
        .preferredColorScheme(.dark)
    }
}

/// Hosts one `UIHostingController` per visited tab, attaching ONLY the active tab to the view hierarchy and physically
/// detaching inactive tabs (`willMove(toParent: nil)`, `removeFromSuperview()`, `removeFromParent()`) so retained scroll
/// offsets and `NavigationStack` state survive tab switches while zero inactive accessibility elements exist in the window.
private struct GooseSingleDoorHost: UIViewControllerRepresentable {
    let selected: RootTabView.Tab
    let context: GooseDoorEnvironment

    func makeUIViewController(context representableContext: Context) -> GooseSingleDoorContainerController {
        let controller = GooseSingleDoorContainerController()
        controller.sync(selected: selected, context: context)
        return controller
    }

    func updateUIViewController(_ uiViewController: GooseSingleDoorContainerController, context representableContext: Context) {
        uiViewController.sync(selected: selected, context: context)
    }
}

@MainActor
private final class GooseSingleDoorContainerController: UIViewController {
    private var controllers: [RootTabView.Tab: UIHostingController<GooseHostedDoor>] = [:]
    private var activeTab: RootTabView.Tab?
    private var lastMode: GooseDataMode?

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .clear
    }

    func sync(selected: RootTabView.Tab, context: GooseDoorEnvironment) {
        let switched = activeTab != nil && activeTab != selected

        if let lastMode, lastMode != context.model.mode {
            for tab in Array(controllers.keys) where tab != selected {
                if let controller = controllers.removeValue(forKey: tab),
                   controller.parent === self || controller.viewIfLoaded?.superview === view {
                    controller.willMove(toParent: nil)
                    controller.viewIfLoaded?.removeFromSuperview()
                    controller.removeFromParent()
                }
            }
        }
        lastMode = context.model.mode

        for (tab, controller) in controllers where tab != selected {
            controller.rootView = GooseHostedDoor(
                tab: tab,
                active: GooseDoorActivity.isActive(tab, selected: selected),
                context: context
            )
            if controller.parent === self || controller.viewIfLoaded?.superview === view {
                controller.willMove(toParent: nil)
                controller.viewIfLoaded?.removeFromSuperview()
                controller.removeFromParent()
            }
        }

        let activeDoor = GooseHostedDoor(
            tab: selected,
            active: GooseDoorActivity.isActive(selected, selected: selected),
            context: context
        )
        let activeController: UIHostingController<GooseHostedDoor>
        if let existing = controllers[selected] {
            existing.rootView = activeDoor
            activeController = existing
        } else {
            let created = UIHostingController(rootView: activeDoor)
            created.overrideUserInterfaceStyle = .dark
            created.view.backgroundColor = .clear
            controllers[selected] = created
            activeController = created
        }

        if activeController.parent !== self || activeController.view.superview !== view {
            addChild(activeController)
            let childView = activeController.view!
            childView.translatesAutoresizingMaskIntoConstraints = false
            childView.frame = view.bounds
            view.addSubview(childView)
            NSLayoutConstraint.activate([
                childView.leadingAnchor.constraint(equalTo: view.leadingAnchor),
                childView.trailingAnchor.constraint(equalTo: view.trailingAnchor),
                childView.topAnchor.constraint(equalTo: view.topAnchor),
                childView.bottomAnchor.constraint(equalTo: view.bottomAnchor),
            ])
            activeController.didMove(toParent: self)
        }

        activeTab = selected
        if switched {
            UIAccessibility.post(notification: .screenChanged, argument: nil)
        }
    }
}

/// The app's first decision: Setup for a fresh install, the shell for everyone else, the bare void while the stores are
/// still answering, a retry when they cannot be read, and the ways out when the dose journal does not open (`GooseArrival`).
/// Nothing here asks the system for anything.
struct GooseArrivalView: View {
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        let theme = model.theme
        ZStack {
            theme.void.ignoresSafeArea()
            switch model.arrival {
            case .loading: Color.clear.accessibilityIdentifier("arrival.loading")
            case .setup: SetupScreen()
            case .locked: GooseStoreLockedView()
            case .journalShut(let hold): JournalHoldPage(hold: hold)
            case .shell: RootTabView()
            }
        }
        .onChange(of: model.arrival, initial: true) { model.sources.activateIfReady() }
        .tint(theme.color(.contentPrimary))
        .environment(\.gooseTheme, theme)
        .environment(\.gooseNumeralStyle, model.prefs.numeralStyle)
        .dynamicTypeSize(...GooseFonts.maxDynamicTypeSize)
        .preferredColorScheme(.dark)
    }
}

/// Shown in place of Setup when the stores cannot be read: Doop's warm amber Slava `store-locked` card
/// (`VAULT RESTORE BARRIER`, 3-row integrity ledger, retry + lock status check, read-only guard).
struct GooseStoreLockedView: View {
    static let eyebrow = "VAULT RESTORE BARRIER"
    static let title = "Local vault temporarily locked"
    /// Both stores are plain files, so nothing here is called encrypted.
    static let detail = "Goose could not open its data just now. Nothing was changed. Unlock this iPhone, then retry."
    static let retry = "Try again"
    static let checkStatus = "Check lock status"
    static let footer = "Zero writes attempted while locked"
    static var copy: [String] { [title, detail, retry] }

    var body: some View { LockedRecoveryView() }
}
