import GooseAppState
import GooseBiohack
import SwiftUI
import struct StrandCore.GooseClock
import WidgetKit

/// Home Screen and Lock Screen dose widget in Optical Obsidian: what is due, with Take, Snooze and Undo as AppIntent
/// buttons. Names stay hidden unless the owner opted in (More → "Hide dose names on widgets & lock screen"); without the
/// App Group the widget fails closed with "Open Goose to finish setup".
struct GooseDoseWidget: Widget {
    var body: some WidgetConfiguration {
        StaticConfiguration(kind: GooseDosePrefs.widgetKind, provider: GooseDoseTimelineProvider()) { entry in
            GooseDoseWidgetView(snapshot: entry.snapshot)
                .widgetURL(WidgetSnapshot.dosesURL)
                .containerBackground(for: .widget) { GooseWidgetPalette.void }
        }
        .configurationDisplayName("Goose doses")
        .description("What is due, with Take, Snooze and a 15-minute Undo.")
        .supportedFamilies(GooseWidgetPalette.families)
    }
}

struct GooseDoseEntry: TimelineEntry {
    let date: Date
    /// nil: no App Group, or nothing readable yet.
    let snapshot: GooseDoseWidgetSnapshot?
}

/// Each timeline read re-resolves the due state from the shared store (off the main actor, in the runner) and asks to be
/// read again when the state next changes on its own: a due time, an overdue flip, a snooze or Undo window ending.
struct GooseDoseTimelineProvider: TimelineProvider {
    var clock: GooseClock = .live()
    func placeholder(in context: Context) -> GooseDoseEntry { GooseDoseEntry(date: clock.snapshot().instant, snapshot: nil) }

    func getSnapshot(in context: Context, completion: @escaping @Sendable (GooseDoseEntry) -> Void) {
        let time = clock.snapshot()
        let stored = context.isPreview ? nil : GooseDosePrefs.group?.held(nowSec: time.epochSeconds, zone: .timeZone(time.zone))?.readOnly
        completion(GooseDoseEntry(date: time.instant, snapshot: stored))
    }

    func getTimeline(in context: Context, completion: @escaping @Sendable (Timeline<GooseDoseEntry>) -> Void) {
        Task {
            let time = clock.snapshot()
            let prefs = GooseDosePrefs.group
            let runner = GooseWidgetActionRunner(storeDirectory: WidgetSnapshot.sharedContainer(), prefs: prefs,
                                                  timeZone: time.zone, nowMs: { time.epochMillis })
            let snapshot = await runner.snapshot()
            let entry = GooseDoseEntry(date: time.instant, snapshot: snapshot)
            // The app draws it again once the journal opens. Until then it looks now and then, in case the app is not opened.
            let wake = snapshot == nil || snapshot?.shut != nil || snapshot?.isHeld == true ? time.instant.addingTimeInterval(15 * 60)
                : snapshot?.wakeAtSec.map { Date(timeIntervalSince1970: TimeInterval($0)) }
            completion(Timeline(entries: [entry], policy: wake.map { .after($0) } ?? .never))
        }
    }
}

/// The generated dark roles (`GooseColorRoles.dark`), never a literal.
enum GooseWidgetPalette {
    static let roles = GooseColorRoles.dark
    static let void = Color(goose: roles[.surfaceVoid])
    static let primary = Color(goose: roles[.contentPrimary])
    static let secondary = Color(goose: roles[.contentSecondary])
    static let tertiary = Color(goose: roles[.contentTertiary])
    static let amber = Color(goose: roles[.signalAmber])

    static var families: [WidgetFamily] {
        #if os(iOS)
        [.systemSmall, .systemMedium, .accessoryRectangular, .accessoryCircular]
        #else
        [.systemSmall, .systemMedium]
        #endif
    }
}

private struct GooseDoseWidgetView: View {
    let snapshot: GooseDoseWidgetSnapshot?
    @Environment(\.widgetFamily) private var family
    @Environment(\.showsWidgetContainerBackground) private var showsBackground

    var body: some View {
        DoseWidgetContent(snapshot: permittedSnapshot, family: family, unavailableLabel: "Open Goose to finish setup",
                          showsBackground: showsBackground)
    }

    private var permittedSnapshot: GooseDoseWidgetSnapshot? {
        guard let snapshot, let prefs = GooseDosePrefs.group, let generation = prefs.externalGeneration,
              snapshot.shut != nil || snapshot.generation == generation,
              snapshot.hideCompoundNames || !prefs.hideCompoundNames else { return nil }
        return snapshot
    }
}
