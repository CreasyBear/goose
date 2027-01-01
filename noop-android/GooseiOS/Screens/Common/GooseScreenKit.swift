import Combine
import GooseAppState
import GooseBiohack
import StrandCore
import SwiftUI
import UIKit
import WhoopStore

/// A Goose page: the void ground, page-edge margins, a quiet title, then the hero and its minor telemetry. Root pages
/// hide the system navigation bar so the instrument owns the top of the screen; pushed pages keep it for the back
/// chevron and hide the dock. A root has no back of its own: the dock is the way to another door.
struct GooseScreen<Content: View>: View {
    /// Nil on Today and Trends, where the date bar is the heading.
    let title: String?
    var subtitle: String?
    /// A tab's root hides the bar; a pushed page keeps it for the back chevron, with an empty inline title.
    var isRoot = true
    /// Doses and Food standing alone: the date bar pinned above the page on the page's own day. Inside Journal the
    /// header (date bar and `Doses | Food` switch) is Journal's, so neither this bar nor the title is drawn twice.
    var dateStepper = false
    @ViewBuilder let content: Content

    @Environment(\.gooseTheme) private var theme

    var body: some View {
        let showsTop = dateStepper
        let showsTitle = title != nil
        Group {
            if showsTop && showsTitle, let title {
                GooseCore14.GooseScreen(mode: .utility) {
                    GooseDateStepper(scope: .page, includesMargins: false)
                } hero: {
                    headerTitle(title)
                } body: { screenBody } dock: { EmptyView() }
            } else if showsTop {
                GooseCore14.GooseScreen(mode: .utility) {
                    GooseDateStepper(scope: .page, includesMargins: false)
                } hero: { EmptyView() } body: { screenBody } dock: { EmptyView() }
            } else if showsTitle, let title {
                GooseCore14.GooseScreen(mode: .utility) { EmptyView() } hero: {
                    headerTitle(title)
                } body: { screenBody } dock: { EmptyView() }
            } else {
                GooseCore14.GooseScreen(mode: .utility) { EmptyView() } hero: { EmptyView() } body: {
                    screenBody
                } dock: { EmptyView() }
            }
        }
        .scrollIndicators(.hidden)
        .accessibilityElement(children: .contain)
        #if os(iOS)
        .toolbar(isRoot ? .hidden : .automatic, for: .navigationBar)
        .toolbar(.hidden, for: .tabBar)
        .toolbarBackground(theme.void, for: .navigationBar)
        .navigationBarTitleDisplayMode(.inline)
        #endif
    }

    private func headerTitle(_ title: String) -> some View {
        let words = title.split(separator: " ", maxSplits: 1).map(String.init)
        return GooseBar(mode: .top(), title: .displayTitle(primary: words.first ?? title, secondary: words.dropFirst().first ?? "")) {
            EmptyView()
        } trailing: {
            EmptyView()
        } send: { _ in }
        .accessibilityAddTraits(.isHeader)
    }

    private var screenBody: some View {
        VStack(alignment: .leading, spacing: GooseSpacing.s12) {
            if let subtitle {
                GooseNumeral(value: subtitle, unit: nil, type: .mono(12), spoken: subtitle)
                    .foregroundStyle(theme.color(.coreMeta))
            }
            content
        }
        .frame(maxWidth: .infinity, alignment: .leading)
        .gooseRootDockRunway(isRoot: isRoot)
    }
}

/// The bottom runway a tab's root page keeps under its last row: the shell's floating dock does not inset the page's
/// scroll view, so the page adds the dock's height, its scrim and 16 pt of air. The dock grows with the door labels'
/// text size and, at accessibility sizes, with the capture orb stacked above it. A pushed page hides the dock: none.
struct GooseRootDockRunway: ViewModifier {
    var isRoot = true

    @Environment(\.dynamicTypeSize) private var dynamicType
    @ScaledMetric(relativeTo: .footnote) private var scaledDockHeight = GooseCore14.rootDockHeight

    func body(content: Content) -> some View {
        content.padding(.bottom, runway)
    }

    private var runway: CGFloat {
        guard isRoot else { return 0 }
        let orb: CGFloat = dynamicType.isAccessibilitySize ? GooseSpacing.coreOrbIOS + 6 : 0
        return GooseCore14.rootDockRunway(dockHeight: scaledDockHeight + orb)
    }
}

extension View {
    /// `GooseRootDockRunway`: every page under the root dock keeps the same runway below its last row.
    func gooseRootDockRunway(isRoot: Bool = true) -> some View {
        modifier(GooseRootDockRunway(isRoot: isRoot))
    }
}

/// The date bar on Today, Trends and Journal, one view for all three: `‹ Tue 8 Dec ›` at the leading margin, then a
/// calm `Today` pill while a past day is shown and the strap pill, both at the trailing margin. ‹ steps back a day, › forward (dimmed and
/// disabled at today), a tap on the date opens the calendar for a longer jump, and a horizontal drag of more than 56 pt
/// steps one day (right is back; left only when a later day exists). Pinned above the scroll on the void.
/// The calendar is the shell's sheet: the tap sets `GooseNavigator.modal`, so the capture bar is gone while it is up.
/// Which day it steps: Today's and Trends' shared `selectedDay`, or Journal's own `pageDay`, both bounded by the
/// 04:00 logical today (`model.today`). Same rules and words for both.
struct GooseDateStepper: View {
    enum Scope: Equatable, Sendable {
        case shared, page

        @MainActor func day(_ model: GooseAppModel) -> PkLocalDate { self == .page ? model.pageDay : model.selectedDay }
        /// The day "today" names in this scope and the last day a step reaches.
        @MainActor func limit(_ model: GooseAppModel) -> PkLocalDate { model.today }
        @MainActor func step(_ delta: Int64, _ model: GooseAppModel) {
            self == .page ? model.stepPage(delta) : model.stepDay(delta)
        }
        @MainActor func reset(_ model: GooseAppModel) { self == .page ? model.resetPage() : model.resetToday() }
        /// A calendar pick is one step of as many days as it takes; the model's own clamp keeps it at or before today.
        @MainActor func select(_ target: PkLocalDate, _ model: GooseAppModel) {
            step(target.epochDay - day(model).epochDay, model)
        }
    }

    static let swipeThreshold: CGFloat = 56
    /// The bar's height and each chevron's square target: Apple's 44 pt floor, as the board draws it.
    static let controlSize: CGFloat = 44
    var scope = Scope.shared
    var includesMargins = true

    @Environment(GooseAppModel.self) private var model
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(\.gooseTheme) private var theme

    init(scope: Scope = .shared, includesMargins: Bool = true) {
        self.scope = scope
        self.includesMargins = includesMargins
    }

    var body: some View {
        let past = day < limit
        // One layout on every door (Today's): the stepper at the leading page margin, the pills at the trailing one, so
        // the date and the strap pill sit in the same place whichever door is lit. Only when the two do not fit on one
        // line does the row split in two.
        ViewThatFits(in: .horizontal) {
            row(past: past)
            VStack(alignment: .leading, spacing: 0) {
                stepper()
                HStack(spacing: 0) {
                    Spacer(minLength: GooseSpacing.s8)
                    pills(past: past)
                }
            }
        }
        .frame(minHeight: Self.controlSize)
        .padding(.horizontal, includesMargins ? GooseSpacing.pageEdge : 0)
        .background(theme.void)
        .contentShape(Rectangle())
        .gesture(DragGesture(minimumDistance: 10).onEnded { drag in
            let dx = drag.translation.width
            if dx > Self.swipeThreshold { step(-1) } else if dx < -Self.swipeThreshold, day < limit { step(1) }
        })
    }

    private func row(past: Bool) -> some View {
        HStack(spacing: 0) {
            stepper().fixedSize()
            Spacer(minLength: GooseSpacing.s4)
            pills(past: past)
        }
    }

    /// `Today` (only on a past day) then the strap pill, hard against the trailing margin.
    private func pills(past: Bool) -> some View {
        HStack(spacing: 0) {
            if past { todayPill.fixedSize() }
            GooseStrapPill().fixedSize()
        }
    }

    private var day: PkLocalDate { scope.day(model) }
    private var limit: PkLocalDate { scope.limit(model) }
    private func step(_ delta: Int64) { scope.step(delta, model) }
    private func reset() { scope.reset(model) }
    /// Nil outside the shell (a page drawn on its own has no sheet host): the date is then a plain heading.
    private var openCalendar: (() -> Void)? {
        guard let navigator else { return nil }
        let scope = scope
        return { navigator.modal = .calendar(scope) }
    }

    /// `‹ Tue 8 Dec ›`
    private func stepper() -> some View {
        let canGoNext = day < limit
        return HStack(spacing: 0) {
            chevron(.back, enabled: true, label: "Previous day", id: "date.prev") { step(-1) }
            // A tap gesture, not a Button: a Button claims the touch, and the row's drag would never see it.
            Text(GooseFormat.editorialDate(day, today: limit))
                .gooseType(.cardTitle, color: .contentPrimary)
                .fontWeight(.semibold)
                .monospacedDigit()
                .lineLimit(1)
                .padding(.horizontal, GooseSpacing.s4)
                .frame(minHeight: Self.controlSize)
                .contentShape(Rectangle())
                .onTapGesture { openCalendar?() }
                .accessibilityLabel(GooseFormat.editorialDate(day, today: limit))
                .accessibilityIdentifier("date.label")
                .accessibilityAddTraits(openCalendar == nil ? .isHeader : [.isButton, .isHeader])
                .accessibilityAction { openCalendar?() }
                .accessibilityHint(openCalendar == nil ? "" : "Opens the calendar")
            chevron(.forward, enabled: canGoNext, label: "Next day", id: "date.next") { step(1) }
        }
    }

    /// Shown only on a past day: this bar's day goes back to today. It changes the day, never the door.
    private var todayPill: some View {
        GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction("date.today", "Today")])) { _ in reset() }
        .accessibilityLabel("Go to today")
        .accessibilityInputLabels(["Today", "Go to today"])
        .accessibilityIdentifier("date.today")
    }

    private func chevron(_ glyph: OrbSpec.Glyph, enabled: Bool, label: String, id: String,
                          action: @escaping () -> Void) -> some View {
        GooseOrb(model: OrbSpec(kind: .navigation, glyph: glyph, action: CoreAction(id, label, enabled: enabled))) { _ in action() }
    }
}

/// The calendar behind every date line: one tap on a day goes there and closes. A day after today is off. The shell presents
/// it from `GooseNavigator.modal`; a pick, "Go to today", close and a swipe down all take it away the same way.
struct GooseCalendarSheet: View {
    /// The title, six weeks and the button, at the standard text size.
    private static let height: CGFloat = 620

    let scope: GooseDateStepper.Scope

    @Environment(GooseAppModel.self) private var model
    @Environment(\.dismiss) private var dismiss
    /// The month on show. Nothing until it is turned: then it is the chosen day's.
    @State private var turned: PkLocalDate?

    var body: some View {
        let day = scope.day(model), today = scope.limit(model)
        GooseSheet(title: "Choose a day", dismiss: { dismiss() }) {
            GooseMonth(month: turned ?? PkLocalDate(epochDay: day.epochDay - Int64(day.components.day - 1)), chosen: day,
                       today: today, latest: today, choose: { picked in
                           scope.select(picked, model)
                           dismiss()
                       }, turn: { turned = $0 })
        } footer: {
            if day < today {
                GooseButton(label: "Go to today", kind: .secondary) {
                    scope.reset(model)
                    dismiss()
                }
            }
        }
        .presentationDetents([.height(Self.height), .large])
        .accessibilityIdentifier("screen.calendar")
    }
}

/// What the app knows about the strap, read in one place. `facts` is the only builder of `GooseStrapFacts` on this phone,
/// and `GooseStrapState.resolve` the only one that decides. A charge is shown only while the strap is connected; a missing
/// value is the dash, never a guess.
struct GooseStrapStatus: Equatable, Sendable {
    enum Link: Equatable, Sendable {
        /// `unpaired`: no strap has ever been linked. `off`: one has, and no link is up yet. `searching`: the app is looking
        /// for it. `connecting`: the link is up and the strap has not answered yet.
        case unpaired, off, bluetoothOff, bluetoothRefused, searching, connecting, connected
    }

    let link: Link
    let batteryPct: Double?
    /// The strap's stored history is arriving now.
    var syncing = false
    /// When history from the strap was last saved.
    var lastSyncedAt: TimeInterval? = nil
    /// `false` while nobody has looked up when that was.
    var lastSyncIsKnown = true
    /// `false` when the strap said it left the wrist. `nil` when it has not said.
    var worn: Bool? = nil
    /// What the last sync came to, when there is something to say about it.
    var syncNote: StrapSyncNote? = nil
    /// Somebody paired a strap: this phone remembers one, one is linked now, or the device list has one (`GooseStrapNow`).
    var paired = true
    /// Sample data shows, and no page speaks of the real strap.
    var sample = false

    /// No strap link exists: Bluetooth has not been asked for.
    static let off = GooseStrapStatus(link: .off, batteryPct: nil, lastSyncIsKnown: false)

    /// The strap while no link exists.
    @MainActor
    static var unlinked: GooseStrapStatus { GooseStrapLink.hasPairedStrap ? .off : GooseStrapStatus(link: .unpaired, batteryPct: nil) }

    /// The one reading of a strap link's state, for every page that names it.
    @MainActor
    static func read(_ live: LiveState) -> GooseStrapStatus {
        let link: Link = switch live.radio {
        case .off: .bluetoothOff
        case .refused: .bluetoothRefused
        case .ready where !live.connected: .searching
        // Some straps stream a heart rate without ever finishing the handshake; they are connected.
        case .ready: live.historyReady || live.heartRate != nil ? .connected : .connecting
        }
        // A charge from an earlier link, or from the strap before this one, is not this strap's charge now.
        return GooseStrapStatus(link: link, batteryPct: live.batteryIsOfThisLink ? live.batteryPct : nil,
                                syncing: live.connected && live.backfilling, lastSyncedAt: live.lastSyncedAt,
                                lastSyncIsKnown: live.lastSyncIsKnown,
                                // `worn` starts as true and outlives a link, so a yes says nothing.
                                worn: live.worn ? nil : false,
                                syncNote: live.syncNote,
                                paired: GooseStrapLink.hasPairedStrap || live.connected)
    }

    /// The strap as `GooseStrapState` asks for it.
    private var facts: GooseStrapFacts {
        GooseStrapFacts(sample: sample, paired: paired && link != .unpaired, allowed: link != .bluetoothRefused,
                        bluetoothOn: link != .bluetoothOff, linked: link == .connecting || link == .connected,
                        ready: link == .connected, worn: worn, syncing: syncing, battery: batteryPct)
    }

    /// `84%`, or the dash when the strap is not connected or has not reported a charge.
    var readout: String {
        guard link == .connected, let batteryPct, batteryPct.isFinite else { return GooseFormatter.noValue }
        return GooseFormatter.percent(batteryPct).text
    }

    /// When history was last saved on this phone: `Synced 20:40`, `Synced Mon 21 Dec`, `Not synced yet`. A sync that saved
    /// nothing does not move it. `Last sync not known yet` is not `Not synced yet`.
    var historyWords: String {
        if lastSyncedAt == nil, !lastSyncIsKnown, !sample { return "Last sync not known yet" }
        let time = GooseClock.live().snapshot()
        return GooseFormatter.synced(lastSyncedAt.map { Int64($0) }, now: time.epochSeconds, zone: .timeZone(time.zone))
    }

    /// The words for `syncNote`.
    var syncWords: String? {
        switch syncNote {
        case nil: nil
        case .notStored: "The phone could not store the history. Free some space and sync again."
        case .notWhole: "Part of the history did not arrive whole. The strap still has it, and Goose asks for it again at the next sync."
        case .nothingSeveralTimes: "The last syncs held no measurements."
        case .leftOut(let count): "\(count) \(count == 1 ? "record" : "records") of the last sync could not be used."
        }
    }

    var state: GooseStrapState { .resolve(facts) }

    /// The state's name without its charge, for the pages that print the charge beside it.
    var linkWords: String {
        if case .connected = state { return GooseStrapState.connected(battery: nil).text }
        return state.text
    }
}

/// The strap for every header. The shell keeps the one copy and hands it down, so no page watches the link itself. It
/// changes only when what it says changes: a heart rate that arrives each second redraws nothing.
///
/// `GooseHeader(title: "Recovery", trailing: .strap(strap.state) { strap.open(navigator, openURL) }, …)`
@Observable @MainActor
final class GooseStrapNow {
    private var seen = GooseStrapStatus(link: .unpaired, batteryPct: nil)
    /// The device list has a strap that somebody paired, on this phone or on the one a backup came from.
    private var isListed = false
    /// What every page shows of the strap. No page works any of it out by itself.
    var status: GooseStrapStatus {
        var status = isListed && seen.link == .unpaired ? GooseStrapStatus.off : seen
        status.paired = status.paired || isListed
        status.sample = sample
        if sample { status.lastSyncedAt = sampleSyncedAt }
        return status
    }
    /// Sample data is on. The shell sets it.
    var sample = false
    /// When the sample person's strap last synced. No link says it: their strap is only in the device list.
    private var sampleSyncedAt: TimeInterval?
    @ObservationIgnored private var changes: AnyCancellable?

    var state: GooseStrapState { status.state }
    /// When history was last saved on this phone, for `GooseFormatter.synced`.
    var syncedAt: Int64? { status.lastSyncedAt.map { Int64($0) } }

    /// Follows `link` from now on. With none, only a strap paired earlier is known.
    func follow(_ link: GooseStrapLink?) {
        changes = nil
        guard let live = link?.live else {
            seen = .unlinked
            return
        }
        read(live)
        // `objectWillChange` comes before the change, so the facts are read on the next turn of the main queue.
        changes = live.objectWillChange.receive(on: DispatchQueue.main).sink { [weak self] _ in self?.read(live) }
    }

    /// Reads the device list again. When it cannot be read, what was known stays.
    func lookUp(_ model: GooseAppModel) async {
        guard let rows = try? await model.readStrapStore({ whoop in
            try whoop.deviceRegistry.all()
        }) else { return }
        let listed = rows.contains(where: GooseStrapLink.isPaired)
        if listed != isListed { isListed = listed }
        sampleSyncedAt = model.inSample ? rows.first { $0.status == .active }.map { TimeInterval($0.lastSeenAt) } : nil
    }

    /// The one answer to a tap on the state. Bluetooth has no page of its own that an app may open, so both of its problems
    /// open Settings for Goose. Sample data is turned off in More.
    func open(_ navigator: GooseNavigator, _ openURL: OpenURLAction) {
        if case .sample = state {
            if navigator.tab != .more { navigator.select(.more) }
            // The second one closes what was left open over More, where the switch stands.
            navigator.select(.more)
            return
        }
        switch state.tapOpens {
        case .strapPage, .pairing: navigator.open(.strapHubAndDevices)
        case .bluetooth, .permission:
            if let settings = URL(string: UIApplication.openSettingsURLString) { openURL(settings) }
        }
    }

    private func read(_ live: LiveState) {
        let next = GooseStrapStatus.read(live)
        if next != seen { seen = next }
    }
}

/// What just happened, for the shell to say. The shell shows it and not the page, so it stays when the page closes. It stands
/// for 5 seconds, for every kind of thing and on every page. One at a time: a new one takes the last one's place.
///
/// ```
/// @Environment(GooseNoticeBoard.self) private var notices: GooseNoticeBoard?
/// notices?.show(title: "Deleted Vial B", detail: "5 logged doses still name it. Undo here, or in …") {
///     // Put everything back. Nothing when it worked, else the words that say why not.
/// }
/// ```
@Observable @MainActor
final class GooseNoticeBoard {
    /// Puts back everything one tap did. It gives nothing when that worked. When it did not, it gives what to say: `Not
    /// undone. Vial A was changed again at 21:12. Undo that first`. That stands as a notice with no Undo.
    typealias Undo = @MainActor () async -> String?

    struct Notice: Identifiable {
        let id: String
        let title: String
        let detail: String?
        let undo: Undo?
        /// On the clock that no time setting moves, `SheetSpec.uptimeMs`.
        let until: Int64
    }

    private static let staysMs: Int64 = 5_000

    private(set) var notice: Notice?
    /// The notice whose Undo runs now. It stays until that is done.
    @ObservationIgnored private var undoing: String?

    /// `id` names the tap. `until` is only for something that happened a moment ago.
    func show(id: String = UUID().uuidString, title: String, detail: String? = nil, until: Int64? = nil, undo: Undo? = nil) {
        notice = Notice(id: id, title: title, detail: detail, undo: undo, until: until ?? SheetSpec.uptimeMs + Self.staysMs)
    }

    /// Runs the Undo on show, once. A second tap finds it running and does nothing.
    func undo() {
        guard let shown = notice, let run = shown.undo, undoing != shown.id else { return }
        undoing = shown.id
        Task {
            let problem = await run()
            if undoing == shown.id { undoing = nil }
            if notice?.id == shown.id { notice = nil }
            if let problem { show(title: problem) }
        }
    }

    /// Its time is over.
    func expire(_ id: String) {
        if undoing != id { clear(id) }
    }

    func clear(_ id: String) {
        if notice?.id == id { notice = nil }
    }
}

/// The date bar's strap status on every door: Today's worded pill (`Not connected`, `Connected 84%`, `Sample data`), never an
/// unlabeled glyph. A tap opens what the state asks for, as in every new header.
struct GooseStrapPill: View {
    @Environment(GooseNavigator.self) private var navigator: GooseNavigator?
    @Environment(GooseStrapNow.self) private var strap: GooseStrapNow?
    @Environment(\.openURL) private var openURL

    var body: some View {
        TodayStrapPill(open: navigator.map { nav in
            {
                if let strap { strap.open(nav, openURL) } else { nav.open(.strapHubAndDevices) }
            }
        })
    }
}

/// A two-or-more way switch as a stepped-obsidian capsule bar: each option a full 44 pt target, the chosen one on an
/// elevated `surfaceSlab` pill with a `1 physical px` hairline rim. Journal's `Doses | Food`.
struct GooseSegmentedSwitch<Option: Hashable & Identifiable>: View {
    let options: [Option]
    @Binding var selection: Option
    let title: KeyPath<Option, String>
    let identifier: KeyPath<Option, String>

    @Environment(\.gooseTheme) private var theme
    @Environment(\.displayScale) private var displayScale

    var body: some View {
        GoosePill(model: PillSpec(kind: .segmented, actions: options.map {
            CoreAction($0[keyPath: identifier], $0[keyPath: title])
        }, selectedId: selection[keyPath: identifier])) { event in
            if let option = options.first(where: { $0[keyPath: identifier] == event.id }) { selection = option }
        }
    }
}

/// ButtonStyle that preserves explicit high-contrast disabled foreground/background tokens without SwiftUI PlainButtonStyle's 0.5 opacity wash.
struct GooseUndimmedButtonStyle: ButtonStyle {
    func makeBody(configuration: Configuration) -> some View {
        configuration.label
    }
}

/// Wraps its children onto as many rows as they need (legends, chip rows), so no entry is ever truncated.
struct GooseFlowLayout: Layout {
    var spacing = GooseSpacing.s12
    var lineSpacing = GooseSpacing.s4

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = rows(width: proposal.width ?? .infinity, subviews)
        let width = rows.map(\.width).max() ?? 0
        let height = rows.map(\.height).reduce(0, +) + lineSpacing * Double(max(rows.count - 1, 0))
        return CGSize(width: proposal.width.map { min($0, width) } ?? width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in rows(width: bounds.width, subviews) {
            var x = bounds.minX
            for index in row.indices {
                let size = subviews[index].sizeThatFits(ProposedViewSize(width: bounds.width, height: nil))
                subviews[index].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(width: min(size.width, bounds.width), height: size.height))
                x += size.width + spacing
            }
            y += row.height + lineSpacing
        }
    }

    private func rows(width: Double, _ subviews: Subviews) -> [(indices: [Int], width: Double, height: Double)] {
        var rows: [(indices: [Int], width: Double, height: Double)] = []
        for index in subviews.indices {
            let size = subviews[index].sizeThatFits(ProposedViewSize(width: width.isFinite ? width : nil, height: nil))
            if let last = rows.last, !last.indices.isEmpty, last.width + spacing + size.width <= width {
                rows[rows.count - 1] = (last.indices + [index], last.width + spacing + size.width, max(last.height, size.height))
            } else {
                rows.append(([index], min(size.width, width), size.height))
            }
        }
        return rows
    }
}

/// On a past day's Doses or Food, under the missed-entry action: brings this page to today, where logging happens now.
/// It writes nothing, never changes a write's date, and leaves Today's own selected day alone.
struct GooseLogOnTodayAction: View {
    let identifier: String
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        GooseRow(model: RowSpec(title: "Go to today to log", accessory: .chevron,
                               action: CoreAction(identifier, "Go to today to log"))) {
            EmptyView()
        } trailing: {
            EmptyView()
        } send: { _ in
            model.resetPage()
        }
        .accessibilityIdentifier(identifier)
        .accessibilityHint("Shows today, where new entries are logged at the current time.")
    }
}

/// A past day's one log action on Doses or Food: a missed dose or meal on exactly this day, at a time the owner picks in
/// the sheet. The day is named in full, with its year, on the action and to VoiceOver. Undo for a dose logged here, and
/// a failed save's message, show under it.
struct GoosePastLogDock: View {
    enum Kind { case dose, meal }
    let kind: Kind
    let bundle: GooseSnapshotBundle
    let open: (GooseEntryTarget) -> Void

    @Environment(GooseAppModel.self) private var model

    var body: some View {
        let target = GooseEntryTarget.past(bundle)
        let words = target?.pastDay.map(GooseFormat.fullDay) ?? bundle.trends.endDayIso
        let label = kind == .dose ? "Log missed dose" : "Log missed meal"
        let header = "Log on \(GooseFormat.isoDay(bundle.trends.endDayIso))"
        VStack(alignment: .leading, spacing: GooseSpacing.s8) {
            GooseNumeral(value: header, unit: nil, type: .cardTitle(primary: header, secondary: ""), spoken: header)
            GoosePill(model: PillSpec(kind: .glass, actions: [CoreAction(kind == .dose ? "doses.logPast" : "food.logPast",
                                                                      "\(label) on \(words)", enabled: target != nil && !model.writing)],
                                      icon: kind == .dose ? "plus" : "fork.knife")) { _ in
                if let target { open(target) }
            }
            GooseUndoList()
        }
    }
}

/// The line at the top of a page of stored scores while they are worked out again. Nothing when `words` is nil.
struct GooseRebuildLine: View {
    let words: String?

    var body: some View {
        if let words {
            Text(words)
                .gooseType(.caption, color: .contentSecondary)
                .frame(maxWidth: .infinity, alignment: .leading)
                .accessibilityIdentifier("scores.rebuild")
        }
    }
}

/// The names the old screens call. Each one that writes a date, a time, a dose or a dash asks `GooseFormatter`; a screen
/// that is rebuilt calls `GooseFormatter` itself.
enum GooseFormat {
    /// What a readout shows when it has no value.
    static let missing = GooseFormatter.noValue

    /// What a page says about where a score comes from, from the core's facts (`CoreRead.DayScore`): the source is named
    /// when it is not the strap, or when the day holds a second score. Both phones say this.
    static func scoreWords(_ source: CoreRead.ScoreSource, alsoFrom: CoreRead.ScoreSource?, device: String?) -> String? {
        switch source {
        case .strap: alsoFrom == nil ? nil : GooseFormatter.source(.strap)
        case .imported: GooseFormatter.source(.whoopImport)
        case .otherDevice: device.map { "From \($0)" }
        }
    }

    /// Why a stored score is missing or old while the core works the history out again. The core's formatter and the list of
    /// "No value" reasons have no words for it yet, so they stand here, once.
    static let beingWorkedOutAgain = "Being worked out again"

    /// The same with how far it is: `Being worked out again, 28 of 120 days`.
    static func beingWorkedOutAgain(done: Int, total: Int) -> String {
        total > 0 ? "\(beingWorkedOutAgain), \(done) of \(total) days" : beingWorkedOutAgain
    }

    static func number(_ value: Double?, digits: Int = 0) -> String? {
        guard let value, value.isFinite else { return nil }
        return String(format: "%.\(digits)f", locale: Locale(identifier: "en_US_POSIX"), value)
    }

    /// The typographic minus (U+2212) every signed readout uses, never the ASCII hyphen.
    static let minus = "\u{2212}"

    /// `+1.2` / `−1.2` (typographic minus), and `±0` for anything that rounds to zero at `digits`, never a signed zero
    /// like `−0` (D55 B3).
    static func signed(_ value: Double?, digits: Int = 1) -> String? {
        guard let value, value.isFinite, let text = number(abs(value), digits: digits) else { return nil }
        if text.allSatisfy({ $0 == "0" || $0 == "." }) { return "±\(text)" }
        return (value > 0 ? "+" : minus) + text
    }

    /// The calendar date on this phone's clock in `timeZone`. It only decides whether a date needs its year.
    private static func today(_ timeZone: TimeZone, clock: GooseClock = .live()) -> PkLocalDate {
        PkLocalDate(epochSec: clock.snapshot().epochSeconds, zone: .timeZone(timeZone))
    }

    /// `21:07`
    static func clock24(_ epochSec: Int64, _ timeZone: TimeZone) -> String {
        GooseFormatter.time(epochSec, zone: .timeZone(timeZone))
    }

    /// `Sat 19 Dec, 21:00`
    static func dayClock(_ epochSec: Int64, _ timeZone: TimeZone = .autoupdatingCurrent, today date: PkLocalDate? = nil) -> String {
        GooseFormatter.dateTime(epochSec, zone: .timeZone(timeZone), today: date ?? today(timeZone))
    }

    /// `Logged by hand: 2.5 mg at 08:00, 100 mg at Sat 19 Dec, 21:00`: what was logged of a compound beside a due dose
    /// (`loggedByHand`). A time that is not of `plainDay` has its date. Nil when there is nothing.
    static func loggedByHand(_ doses: [NearDose], plainDay: PkLocalDate?, zone: TimeZone) -> String? {
        guard !doses.isEmpty else { return nil }
        let words = doses.map { entry in
            let amount = entry.amount.flatMap { amount in entry.unit.map { dose(amount, $0) } } ?? "an amount not recorded"
            let isPlain = DoseDueSlots.logicalDay(nowSec: entry.takenAtSec, zone: .timeZone(zone)) == plainDay
            return "\(amount) at \(isPlain ? clock24(entry.takenAtSec, zone) : dayClock(entry.takenAtSec, zone))"
        }
        return "Logged by hand: \(words.joined(separator: ", "))"
    }

    /// Fixed 24-hour `HH:mm:ss` clock (`02:14:32`) for R-R beat readouts.
    static func clock24Seconds(_ epochSec: Int64, _ timeZone: TimeZone) -> String {
        var calendar = Calendar(identifier: .gregorian)
        calendar.timeZone = timeZone
        let date = Date(timeIntervalSince1970: TimeInterval(epochSec))
        let comps = calendar.dateComponents([.hour, .minute, .second], from: date)
        return String(format: "%02d:%02d:%02d", comps.hour ?? 0, comps.minute ?? 0, comps.second ?? 0)
    }

    /// `Sun 20 Dec`: the 04:00 day the bundle is about, so at 02:30 it is still the day before.
    static func logicalDayLabel(_ bundle: GooseSnapshotBundle) -> String {
        guard let logical = PkLocalDate(iso: bundle.today.dayIso) else {
            return day(bundle.today.nowEpochSec, bundle.timeZone)
        }
        return GooseFormatter.shortDate(logical, today: PkLocalDate(epochSec: bundle.today.nowEpochSec, zone: .timeZone(bundle.timeZone)))
    }

    /// `Tue 22 Dec`
    static func day(_ epochSec: Int64, _ timeZone: TimeZone) -> String {
        GooseFormatter.shortDate(PkLocalDate(epochSec: epochSec, zone: .timeZone(timeZone)), today: today(timeZone))
    }

    /// `Saturday 12 December 2026`
    static func fullDay(_ day: PkLocalDate) -> String { GooseFormatter.longDate(day) }

    /// An ISO `yyyy-MM-dd` day as `day` writes it, or the text itself when it is not one.
    static func isoDay(_ iso: String) -> String {
        guard let date = PkLocalDate(iso: iso) else { return iso }
        return GooseFormatter.shortDate(date, today: today(.autoupdatingCurrent))
    }

    /// `19 Nov`
    static func monthDay(_ day: PkLocalDate) -> String { GooseFormatter.axisDate(day) }

    /// `Tue 8 Dec`
    static func editorialDate(_ day: PkLocalDate, today: PkLocalDate) -> String {
        GooseFormatter.shortDate(day, today: today)
    }

    /// Day Strain (0–21): `13.2`
    static func strain(_ value: Double?) -> String? {
        guard let value, value.isFinite else { return nil }
        return GooseFormatter.strain(value).text
    }

    /// `7h 12m`, `40 min`
    static func hoursMinutes(_ minutes: Double?) -> String? {
        guard let minutes, minutes.isFinite, minutes >= 0 else { return nil }
        return GooseFormatter.duration(minutes: minutes).text
    }

    static func p(_ value: Double?) -> String {
        guard let value, value.isFinite else { return "–" }
        return value < 0.001 ? "<0.001" : String(format: "%.3f", locale: Locale(identifier: "en_US_POSIX"), value)
    }

    /// `0.125 mg`: every digit that was saved.
    static func dose(_ amount: Double, _ unit: DoseUnit) -> String { GooseFormatter.amount(amount, unit: unit).text }

    /// A logged dose's amount. One with no amount says so and never reads as zero (DOSES-013), and so does one that cannot be read.
    static func dose(_ record: GooseDoseRecord) -> String {
        record.unreadable == true ? DoseEvent.unreadableText : record.doseUnknown == true ? GooseFormatter.amountNotRecorded : dose(record.amount, record.unit)
    }

    /// When a dose was taken, on the clock it was logged on: `Sat 19 Dec, 21:00`, or `Sat 19 Dec, 21:00 local time` when
    /// that is another clock than `fallback`, the phone's zone, has for that moment.
    static func taken(_ record: GooseDoseRecord, _ fallback: TimeZone, showsDay: Bool = true) -> String {
        let zone = PkZone.timeZone(fallback)
        guard showsDay else {
            return GooseFormatter.timeWithPlace(record.takenAtEpochSec, loggedOffsetSec: record.utcOffsetSeconds, zone: zone, place: nil)
        }
        return GooseFormatter.dateTime(record.takenAtEpochSec, zone: zone, today: today(fallback), loggedOffsetSec: record.utcOffsetSeconds)
    }
}

/// A compound's palette dot in its one app-wide colour (`GooseSnapshotBundle.compoundSlots`). A compound with no slot
/// (more compounds than palette colours) gets a neutral dot, so a colour never names two compounds on one screen.
struct GooseCompoundDot: View {
    let compoundId: String
    @Environment(\.gooseTheme) private var theme
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        // The place alone gives the colour, never the name.
        let dotColor = model.compoundColor(compoundId, theme)
            ?? theme.color(.contentTertiary).opacity(0.5)
        Circle().fill(dotColor)
            .frame(width: GooseSpacing.s8, height: GooseSpacing.s8)
            .accessibilityHidden(true)
    }
}

/// A row under a stable domain key, for `ForEach` (never an array offset).
struct GooseKeyedRow<Row>: Identifiable {
    let id: String
    let row: Row
}

extension Array {
    /// Each element under `key`, with `#2`, `#3`… appended to a key already used, so two value-identical rows still get
    /// distinct ids (D50 n3) and every id stays the same across rebuilds of the same snapshot.
    func keyed(by key: (Element) -> String) -> [GooseKeyedRow<Element>] {
        var seen: [String: Int] = [:]
        return map { element in
            let base = key(element)
            let count = seen[base, default: 0] + 1
            seen[base] = count
            return GooseKeyedRow(id: count == 1 ? base : "\(base)#\(count)", row: element)
        }
    }
}
