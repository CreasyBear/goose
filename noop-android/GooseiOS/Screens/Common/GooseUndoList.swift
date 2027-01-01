import GooseAppState
import GooseBiohack
import SwiftUI

/// The rules of a due row's swipe and of the Undo it leaves behind, free of any view.
enum GooseDueRules {
    static let rowHeight: CGFloat = 52
    /// A swipe to the right takes the dose once it has travelled this far, or 35% of the row if that is less.
    static let swipeDistance: CGFloat = 120
    /// The just-taken row stays in place, with its Undo, this long.
    static let undoWindow: TimeInterval = 5

    static func swipeThreshold(rowWidth: CGFloat) -> CGFloat { min(swipeDistance, max(rowWidth, 0) * 0.35) }

    /// A lifted drag takes the dose only when it went right, mostly sideways, past the threshold.
    static func swipeTakes(translation: CGSize, rowWidth: CGFloat) -> Bool {
        translation.width >= swipeThreshold(rowWidth: rowWidth) && translation.width > abs(translation.height) * 1.5
    }

    static func undoOffered(takenAt: Date, now: Date) -> Bool {
        let elapsed = now.timeIntervalSince(takenAt)
        return elapsed >= 0 && elapsed < undoWindow
    }

    /// What a row says under the name: the dose and its time, and what of the same compound was already taken today.
    static func detail(_ slot: GooseDueCheckIn, timeZone: TimeZone) -> String {
        var parts = [GooseFormat.dose(slot.doseAmount, slot.doseUnit), GooseFormat.clock24(slot.scheduledEpochSec, timeZone)]
        if let taken = slot.sameCompoundTakenTodayMg, taken > 0, let text = GooseFormat.number(taken, digits: taken < 10 ? 1 : 0) {
            parts.append("\(text) mg taken today")
        }
        return parts.joined(separator: " · ")
    }
}

/// One tap that wrote something. `title` is what it did, `Deleted Vial B`, and `detail` the time of the tap, `21:04`.
/// `minutesLeft` is how long it can still be undone.
struct GooseUndoItem: Identifiable, Hashable, Sendable {
    let id: String
    let title: String
    let detail: String
    let minutesLeft: Int
}

/// The section "Can be undone": one row for each tap that wrote something, whatever it was. The twin of `GooseUndoList.kt`.
/// The caller gives the rows, the newest first, and nothing is drawn when there are none.
///
/// `undo` gets the id of the row. One Undo runs at a time: until its row is gone, no tap here starts another.
struct GooseUndoList: View {
    private enum Rows {
        case items([GooseUndoItem], undo: (String) -> Void)
        case receipts(excluding: Set<String>, preview: [GooseUndoReceipt])
    }

    /// Bottom padding anchoring a floating undo receipt ~3 pt above the rendered root dock capsule.
    static let floatingDockOffset: CGFloat = 63
    /// Rendered height of the root dock above the bottom safe area (55 pt capsule + 5 pt vertical inset).
    static let floatingDockTopClearance: CGFloat = 60

    /// Opaque bottom scrim strictly inside the floating undo toast envelope down to the root dock top edge,
    /// with zero upward bleed shadow above the toast border so CTAs above never dim and no content peeks below.
    static func floatingDockScrim(theme: GooseSwiftUITheme) -> some View {
        theme.void
            .frame(height: 34)
            .allowsHitTesting(false)
            .accessibilityHidden(true)
    }

    private let rows: Rows

    init(items: [GooseUndoItem], undo: @escaping (String) -> Void) {
        rows = .items(items, undo: undo)
    }

    /// The old call, until Today and Journal read the core's own list: the receipts of this source, but not those a due row
    /// still shows in place. `previewReceipts` stand in where there are none, for a capture.
    init(excluding: Set<String> = [], previewReceipts: [GooseUndoReceipt] = []) {
        rows = .receipts(excluding: excluding, preview: previewReceipts)
    }

    var body: some View {
        switch rows {
        case .items(let items, let undo): GooseUndoRows(items: items, undo: undo)
        case .receipts(let excluding, let preview): GooseReceiptUndoList(excluding: excluding, preview: preview)
        }
    }
}

private struct GooseUndoRows: View {
    /// An Undo that has not taken its row away by now did not work, and may be tried again.
    private static let settles: Duration = .seconds(5)
    private static let rowHeight: CGFloat = 68

    let items: [GooseUndoItem]
    let undo: (String) -> Void

    @State private var once = GooseUndoOnce()

    var body: some View {
        if !items.isEmpty {
            VStack(alignment: .leading, spacing: 0) {
                GooseText("Can be undone", role: .sectionTitle)
                    .accessibilityAddTraits(.isHeader)
                    .padding(.bottom, GooseSpacing.s8)
                ForEach(items) { item in
                    if item.id != items.first?.id {
                        GooseRowLine()
                    }
                    row(item)
                }
            }
            .task(id: once.running) {
                guard once.running != nil, (try? await Task.sleep(for: Self.settles)) != nil else { return }
                once.done()
            }
            .onChange(of: items) { _, now in
                if !now.contains(where: { $0.id == once.running }) { once.done() }
            }
        }
    }

    private func row(_ item: GooseUndoItem) -> some View {
        HStack(spacing: GooseSpacing.s12) {
            VStack(alignment: .leading, spacing: GooseSpacing.s4) {
                GooseText(item.title, role: .rowTitle)
                GooseText("\(item.detail), for \(GooseFormatter.remaining(minutes: item.minutesLeft))", role: .detail)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .accessibilityElement(children: .combine)
            GooseButton(GooseAction(label: "Undo", spoken: "Undo \(item.title)") {
                if once.start(item.id) { undo(item.id) }
            }, kind: .quiet, icon: .undo, working: once.running == item.id)
            .accessibilityIdentifier("undo.\(item.id)")
        }
        .padding(.vertical, GooseSpacing.s8)
        .frame(minHeight: Self.rowHeight)
    }
}

/// The receipts of this session as rows. They are read again once a minute while the scene is active and its door is lit,
/// so an Undo whose time is over goes by itself.
private struct GooseReceiptUndoList: View {
    let excluding: Set<String>
    let preview: [GooseUndoReceipt]

    @Environment(GooseAppModel.self) private var model
    @Environment(\.scenePhase) private var scenePhase
    @Environment(\.gooseDoorIsActive) private var doorIsActive

    var body: some View {
        TimelineView(.animation(minimumInterval: 60, paused: scenePhase != .active || !doorIsActive)) { context in
            let live = model.liveReceipts(at: context.date)
            let receipts = (live.isEmpty ? preview : live)
                .filter { !excluding.contains($0.id) }
                .sorted { $0.at > $1.at }
            VStack(alignment: .leading, spacing: 0) {
                GooseUndoRows(items: receipts.map { Self.item($0, now: context.date) }) { id in
                    guard !model.writing, let receipt = live.first(where: { $0.id == id }) else { return }
                    _ = model.undo(receipt, within: GooseAppModel.undoWindow)
                }
                GooseWriteErrorLine()
            }
        }
    }

    private static func item(_ receipt: GooseUndoReceipt, now: Date) -> GooseUndoItem {
        let left = GooseAppModel.undoWindow - now.timeIntervalSince(receipt.at)
        return GooseUndoItem(id: receipt.id, title: receipt.label,
                             detail: GooseFormatter.time(Int64(receipt.at.timeIntervalSince1970), zone: .timeZone(.current)),
                             minutesLeft: max(1, Int((left / 60).rounded(.up))))
    }
}

/// The last failed write in this source, with what to do next; it clears when that source's next write succeeds.
struct GooseWriteErrorLine: View {
    @Environment(GooseAppModel.self) private var model

    var body: some View {
        if let message = model.visibleWriteError {
            GooseProblemLine(text: "\(message) Try again.")
                .padding(.vertical, GooseSpacing.s8)
                .accessibilityIdentifier("write.error")
        }
    }
}
