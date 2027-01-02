import GooseCore
import GooseBiohack
import GooseAppState
import GooseScreenInterfaces
import SwiftUI
import UIKit

/// The shell retains inactive doors but detaches their views from the window. Track the
/// attached destinations so a push or an interactive pop between instruments stays wide.
@MainActor
struct GooseInstrumentOrientation: UIViewRepresentable {
    private static let attached = NSHashTable<Marker>.weakObjects()

    static func mask(for window: UIWindow?) -> UIInterfaceOrientationMask {
        guard let window, attached.allObjects.contains(where: { $0.window === window }) else { return .portrait }
        return .allButUpsideDown
    }

    final class Marker: UIView {
        private weak var previousWindow: UIWindow?

        override func didMoveToWindow() {
            super.didMoveToWindow()
            let old = previousWindow
            previousWindow = window
            if let window {
                GooseInstrumentOrientation.attached.add(self)
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            } else {
                GooseInstrumentOrientation.attached.remove(self)
            }
            // Let the incoming destination attach before deciding whether to restore portrait.
            guard let old, old !== window else { return }
            Task { @MainActor [weak old] in
                guard let old, GooseInstrumentOrientation.mask(for: old) == .portrait else { return }
                old.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
                if let scene = old.windowScene, scene.activationState == .foregroundActive,
                   scene.interfaceOrientation.isLandscape {
                    scene.requestGeometryUpdate(.iOS(interfaceOrientations: .portrait))
                }
            }
        }
    }

    func makeUIView(context: Context) -> Marker {
        let marker = Marker()
        marker.isUserInteractionEnabled = false
        return marker
    }

    func updateUIView(_ uiView: Marker, context: Context) {}
}

typealias JournalSegment = GooseJournalController.JournalSegment

enum RouteOrigin: String, Hashable, Sendable {
    case today
    case journal
    case trends
    case more
    case external
}

struct JournalRoute: Equatable, Hashable, Sendable {
    let day: GooseScreenInterfaces.LogicalDay
    let segment: JournalSegment
    let origin: RouteOrigin

    init(day: GooseScreenInterfaces.LogicalDay, segment: JournalSegment, origin: RouteOrigin) {
        self.day = day
        self.segment = segment
        self.origin = origin
    }
}

/// Journal's three pages behind one sticky switch. The choice lives in `GooseNavigator`, so it survives a tab change, a
/// pushed page, a sheet and a resume.
enum GooseJournalSegment: String, CaseIterable, Identifiable, Sendable {
    case doses = "Doses", food = "Food", behaviours = "Behaviours"
    var id: Self { self }
    var accessibilityId: String { "journal.segment.\(rawValue.lowercased())" }
}

/// The Trends window a scale control asks for. Two cases, so 21d and 90d can never share one callback again.
enum GooseTrendWindow: Int, CaseIterable, Sendable {
    case days21 = 21, days90 = 90
}

/// The deep instruments (36 h timeline, R-R intervals, night breakdown, aligned nights, regime shift) shown in the
/// shell navigation stack.
enum GooseInstrumentRoute: String, CaseIterable, Hashable, Sendable {
    case timeline36h, rrIntervals, nightBreakdown, alignedNights, regimeShift

    @MainActor @ViewBuilder
    func screen(model: GooseAppModel, navigator: GooseNavigator?) -> some View {
        switch self {
        case .timeline36h: TimelineDestination(model: model, navigator: navigator, origin: nil)
        case .rrIntervals: RRIntervalsSheet().background(GooseInstrumentOrientation())
        case .nightBreakdown: NightBreakdownScreen()
        case .alignedNights: AlignedNightsDetailScreen()
        case .regimeShift: RegimeShiftDetailScreen()
        }
    }
}

/// A Behaviours visit carries the logical date independently of the cursor, which
/// can be on the preceding civil date. The screen adapts to the current size class.
struct TimelineRoute: Hashable, Sendable {
    let day: GooseScreenInterfaces.LogicalDay
    let selectedEpochSec: Int64?
    let landscape: Bool
}

/// The two destinations share a single visit. Stepping changes the read window,
/// never the navigation key or the cursor used to identify a fresh selection.
@MainActor
final class TimelineHour: Hashable {
    let anchor: Int64?
    var start: Int64?

    init(anchor: Int64?) {
        self.anchor = anchor
        start = anchor
    }

    nonisolated static func == (lhs: TimelineHour, rhs: TimelineHour) -> Bool { lhs === rhs }
    nonisolated func hash(into hasher: inout Hasher) { hasher.combine(ObjectIdentifier(self)) }
}

private struct TimelineDestination: View {
    let model: GooseAppModel
    let navigator: GooseNavigator?
    let origin: TimelineRoute?
    @Environment(\.dismiss) private var dismiss
    @State private var lastHour: TimelineHour?

    var body: some View {
        Timeline36hScreen(
            model: model, navigator: navigator,
            initialSelectedEpochSec: origin?.selectedEpochSec,
            onOpenRrHour: { anchor in
                let hour = lastHour.flatMap { $0.anchor == anchor ? $0 : nil } ?? TimelineHour(anchor: anchor)
                lastHour = hour
                navigator?.open(.rrHour(hour))
            },
            onOpenBehaviours: {
                if let origin, let day = PkLocalDate(iso: origin.day.isoDate) {
                    GooseDateStepper.Scope.page.select(day, model)
                    dismiss()
                } else {
                    GooseDateStepper.Scope.page.select(model.selectedDay, model)
                    navigator?.openJournal(.behaviours)
                }
            }
        )
        .background(GooseInstrumentOrientation())
    }
}

/// Every page the shell pushes, as one value type on the one history (`GooseNavigator.path`). A link pushes a route by
/// value; `GooseRouteDestination` is the single place that turns it into a screen.
enum GooseRoute: Hashable, Sendable {
    case strapAdvancedBleSafety
    case aboutLicences
    case licence(name: String)
    case dosesCalendar
    case dosesOverlay
    case stackDetail(programId: String)
    case substancesWeek
    case stackRecipes
    case foodWeek
    case foodWeekDay(day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case liveWorkout
    case foodEnergyAndPlan
    case foodEnergy(day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case dietPlan(day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case dietQuality(day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case foodSettings(day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case mealDetail(mealId: String, day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case mealEdit(mealId: String, expectedRevision: Int64, day: GooseScreenInterfaces.LogicalDay, origin: RouteOrigin = .journal)
    case recoveryDetail
    case stressAndBreathe
    case strainAndWorkouts
    case sleepHistoryAndPlanner
    case sleepPlanner
    case healthMonitor
    case metricHistory(metricKey: String?)
    case instrument(GooseInstrumentRoute)
    case timeline(TimelineRoute)
    case rrHour(TimelineHour)
    case ecgArchive
    case strapHubAndDevices
    case wristAlerts
    case hardwareTelemetry
    case hardwareTelemetryTab(DiagnosticsRoute.TelemetryTab)
    case bloodworkVault
    case healthspan
    case biohackLab
    case trials(findingId: String? = nil, trialId: String? = nil, origin: RouteOrigin = .more)
    case behaviourImpact(questionId: String, outcome: String = "recovery", day: GooseScreenInterfaces.LogicalDay? = nil, origin: RouteOrigin = .journal)
    case dayReviewAndSettings
    case deltasDetail
    case crashSafeMode
    case dataUpdate
    case profile
    case privacyHealthData
    case privacyLockPrefs
    case backupRestore
}

/// The one destination handler, registered once on every door's stack above any conditional content.
struct GooseRouteDestination: View {
    let route: GooseRoute

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?

    var body: some View {
        switch route {
        case .strapAdvancedBleSafety: BluetoothSafetyRoute()
        case .aboutLicences: AboutLicencesView()
        case .licence(let name): LicenceText(name: name)
        case .dosesCalendar: DosesCalendarScreen()
        case .dosesOverlay: DosesOverlayScreen()
        case .stackDetail(let programId): StackDetailScreen(programId: programId)
        case .substancesWeek: DosesScreen(showWeekOverview: true)
        case .stackRecipes: StackRecipesSheetView()
        case .foodWeek: FoodWeekHostView()
        case .foodWeekDay(let day, let origin): FoodWeekHostView(initialDay: day, origin: origin)
        case .liveWorkout: LiveWorkoutScreen()
        case .foodEnergyAndPlan: FoodEnergyHostView()
        case .foodEnergy(let day, let origin): FoodEnergyHostView(initialDay: day, origin: origin)
        case .dietPlan(let day, let origin): DietPlanHostView(day: day, origin: origin)
        case .dietQuality(let day, let origin): DietQualityHostView(day: day, origin: origin)
        case .foodSettings(let day, let origin): FoodSettingsHostView(day: day, origin: origin)
        case .mealDetail(let mealId, let day, let origin): MealDetailHostView(mealId: mealId, day: day, origin: origin)
        case .mealEdit(let mealId, let expectedRevision, let day, let origin):
            MealEditHostView(mealId: mealId, expectedRevision: expectedRevision, day: day, origin: origin)
        case .recoveryDetail: RecoveryDetailScreen()
        case .stressAndBreathe: StressAndBreatheScreen()
        case .strainAndWorkouts: StrainAndWorkoutsScreen()
        case .sleepHistoryAndPlanner: SleepHistoryAndPlannerScreen()
        case .sleepPlanner: SleepPlannerView()
        case .healthMonitor: HealthMonitorScreen()
        case .metricHistory(let metricKey): MetricHistoryScreen(initialMetricKey: metricKey)
        case .instrument(let route): route.screen(model: model, navigator: navigator)
        case .timeline(let origin): TimelineDestination(model: model, navigator: navigator, origin: origin)
        case .rrHour(let hour):
            RRIntervalsSheet(initialWindowStartSec: hour.start, onWindowChanged: { hour.start = $0 })
                .background(GooseInstrumentOrientation())
        case .ecgArchive: ECGArchiveScreen()
        case .strapHubAndDevices: StrapHubAndDevicesScreen()
        case .wristAlerts: WristAlertsScreen()
        case .hardwareTelemetry: DiagnosticsRoute()
        case .hardwareTelemetryTab(.ecgArchive): ECGArchiveScreen()
        case .hardwareTelemetryTab(let tab): DiagnosticsRoute(initialTab: tab)
        case .bloodworkVault: BloodworkVaultScreen()
        case .healthspan: HealthspanScreen()
        case .biohackLab: TrialsHostView()
        case .trials(let findingId, let trialId, let origin):
            TrialsHostView(findingId: findingId, initialTrialId: trialId, origin: origin)
        case .behaviourImpact(let questionId, let outcome, let day, let origin):
            BehaviourImpactHostView(questionId: questionId, outcome: outcome, day: day, origin: origin)
        case .dayReviewAndSettings: DayReviewAndSettingsScreen()
        case .deltasDetail: TrendsDeltasDetailView()
        case .crashSafeMode: CrashSafeModeView()
        case .dataUpdate: DataUpdateView()
        case .profile: ProfileView()
        case .privacyHealthData: PrivacyHealthDataView()
        case .privacyLockPrefs: DayReviewAndSettingsScreen(initialFocus: .privacyLock)
        case .backupRestore: GooseBackupRestoreRouteView()
        }
    }
}

/// The sheets and covers the shell itself presents. One value in `GooseNavigator.modal` is the whole presentation state,
/// so the bottom chrome can tell that a modal is up whichever one it is.
enum GooseShellModal: Identifiable, Equatable {
    /// The capture sheet the bar opened.
    case capture(GooseCaptureRequest)
    /// The date bar's calendar, for the day that bar steps (Today's and Trends' shared day, or Journal's own).
    case calendar(GooseDateStepper.Scope)
    /// The full-screen Pocket Pond portal.
    case pocketPond
    /// The dose schedule editor sheet.
    case schedule(ProgramEditorStart)
    /// The 36h Timeline Bedtime Cutoff drawer.
    case timelineCutoff
    /// The R-R Intervals transport drawer.
    case rrTransport
    /// The on-device natural-language quick note composer L2.5 sheet with originating entry target.
    case conciergeComposer(GooseEntryTarget? = nil)

    var id: String {
        switch self {
        case .capture(let request): "capture|\(request.id)"
        case .calendar(let scope): "calendar|\(scope)"
        case .pocketPond: "pocketPond"
        case .schedule(let start): "schedule|\(start.modalId)"
        case .timelineCutoff: "timelineCutoff"
        case .rrTransport: "rrTransport"
        case .conciergeComposer(let target): target.map { "conciergeComposer|\($0.id)" } ?? "conciergeComposer"
        }
    }

    var isFullScreen: Bool {
        #if os(iOS)
        switch self {
        case .pocketPond: true
        case .capture, .calendar, .schedule, .timelineCutoff, .rrTransport, .conciergeComposer: false
        }
        #else
        false
        #endif
    }
}

/// What the shell's bottom chrome shows, decided in one place from the lit door, the pushed depth and the shell's own
/// modal: the dock and detached white `+` capture FAB on all four root doors with no sheet up.
struct GooseShellChrome: Equatable, Sendable {
    let showsDock: Bool
    let showsCaptureBar: Bool

    static func resolve(tab: RootTabView.Tab, depth: Int, modal: Bool) -> GooseShellChrome {
        let root = depth == 0
        return GooseShellChrome(showsDock: root, showsCaptureBar: root && !modal && tab.hostsCapture)
    }
}
